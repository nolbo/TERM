// A Go program that exercises what is hard for a signal-based engine:
// asynchronous preemption (SIGURG to running threads), many OS threads making
// file system calls at once, subprocesses, sockets and signal delivery.
package main

import (
	"crypto/sha256"
	"fmt"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"sort"
	"sync"
	"syscall"
	"time"
)

func spin(d time.Duration) uint64 {
	var n uint64
	for end := time.Now().Add(d); time.Now().Before(end); n++ {
	}
	return n
}

func main() {
	runtime.GOMAXPROCS(4)
	dir, _ := os.MkdirTemp("", "gostress")
	defer os.RemoveAll(dir)

	// Tight loops that only asynchronous preemption can interrupt.
	var wg sync.WaitGroup
	start := time.Now()
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() { defer wg.Done(); spin(300 * time.Millisecond) }()
	}
	ticks := 0
	for t := time.NewTicker(20 * time.Millisecond); time.Since(start) < 250*time.Millisecond; <-t.C {
		ticks++
	}
	wg.Wait()
	fmt.Println("preemption", ticks >= 8)

	// Concurrent file system work from many threads.
	var mu sync.Mutex
	sums := map[string]string{}
	for w := 0; w < 16; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; i < 50; i++ {
				name := filepath.Join(dir, fmt.Sprintf("w%d-%d", w, i))
				data := []byte(fmt.Sprintf("worker %d file %d", w, i))
				if err := os.WriteFile(name, data, 0644); err != nil {
					panic(err)
				}
				read, err := os.ReadFile(name)
				if err != nil || string(read) != string(data) {
					panic(fmt.Sprint("mismatch ", err))
				}
				if _, err := os.Stat(name); err != nil {
					panic(err)
				}
				if i%2 == 0 {
					os.Rename(name, name+".r")
				}
			}
			sum := sha256.Sum256([]byte(fmt.Sprint(w)))
			mu.Lock()
			sums[fmt.Sprint(w)] = fmt.Sprintf("%x", sum[:4])
			mu.Unlock()
		}(w)
	}
	wg.Wait()
	entries, _ := os.ReadDir(dir)
	fmt.Println("files", len(entries), len(sums))

	// Subprocesses, in parallel.
	outs := make([]string, 6)
	for i := range outs {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			out, err := exec.Command("/bin/sh", "-c", fmt.Sprintf("echo child %d; ls / | wc -l", i)).Output()
			if err != nil {
				panic(err)
			}
			outs[i] = string(out)
		}(i)
	}
	wg.Wait()
	sort.Strings(outs)
	fmt.Println("children", len(outs), outs[0] != "")

	// TCP over loopback.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		panic(err)
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				buf := make([]byte, 64)
				n, _ := c.Read(buf)
				c.Write(append([]byte("echo:"), buf[:n]...))
				c.Close()
			}(c)
		}
	}()
	replies := 0
	for i := 0; i < 20; i++ {
		c, err := net.Dial("tcp", ln.Addr().String())
		if err != nil {
			panic(err)
		}
		c.Write([]byte("ping"))
		buf := make([]byte, 64)
		n, _ := c.Read(buf)
		if string(buf[:n]) == "echo:ping" {
			replies++
		}
		c.Close()
	}
	ln.Close()
	fmt.Println("tcp", replies)

	// Signals delivered to a Go handler while threads are busy.
	ch := make(chan os.Signal, 4)
	signal.Notify(ch, syscall.SIGUSR1)
	go spin(200 * time.Millisecond)
	syscall.Kill(os.Getpid(), syscall.SIGUSR1)
	select {
	case s := <-ch:
		fmt.Println("signal", s)
	case <-time.After(3 * time.Second):
		fmt.Println("signal lost")
	}
	fmt.Println("uid", os.Getuid(), "exe", func() string { p, _ := os.Executable(); return filepath.Base(p) }())
}
