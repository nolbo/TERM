"""Drives an interactive bash through a pseudo-terminal, under the engine or
the real kernel (bubblewrap), and checks job control, Ctrl-C, Ctrl-Z, window
size changes and input:

    tests/pty_session.py ENGINE ROOTFS [engine|kernel]

The root file system needs bash, stty, sleep and python3. Exits non-zero
when a check fails.
"""
import os, pty, sys, time, select, fcntl, termios, struct, signal
engine, root = sys.argv[1], sys.argv[2]
mode = sys.argv[3] if len(sys.argv) > 3 else "engine"
if mode == "engine":
    argv = [engine, "--rootfs", root, "--bind", "/proc:/proc", "--bind", "/dev:/dev", "--bind", "/sys:/sys", "--cwd", "/root", "--",
            "/usr/bin/env", "-i", "TERM=xterm", "HOME=/root", "PATH=/usr/bin:/bin", "/bin/bash", "--norc", "-i"]
else:
    argv = ["bwrap", "--bind", root, "/", "--proc", "/proc", "--dev", "/dev", "--uid", "0", "--gid", "0", "--chdir", "/root",
            "/usr/bin/env", "-i", "TERM=xterm", "HOME=/root", "PATH=/usr/bin:/bin", "/bin/bash", "--norc", "-i"]
pid, fd = pty.fork()
if pid == 0:
    os.execvp(argv[0], argv)
out = b""
def read_for(seconds):
    global out
    end = time.time() + seconds
    while time.time() < end:
        r, _, _ = select.select([fd], [], [], 0.05)
        if r:
            try:
                out += os.read(fd, 65536)
            except OSError:
                return
def send(text, wait=0.6):
    os.write(fd, text.encode() if isinstance(text, str) else text)
    read_for(wait)
read_for(1.0)
send("PS1='$ '\n")
send("stty size\n")
fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", 33, 101, 0, 0))
send("trap 'echo WINCH' WINCH; sleep 0.3; stty size\n", 1.0)
send("sleep 100\n", 0.5)
send(b"\x03", 0.6)            # Ctrl-C ends the foreground job
send("echo after-ctrl-c $?\n")
send("sleep 101\n", 0.5)
send(b"\x1a", 0.6)            # Ctrl-Z stops it
send("jobs\n")
send("bg; jobs\n")
send("kill %1; sleep 0.2; jobs; echo killed\n", 1.0)
send("cat > /tmp/typed <<'X'\nhello\nX\ncat /tmp/typed\n")
send("python3 -c 'import os; print(os.isatty(0), os.getpgrp() == os.tcgetpgrp(0))'\n", 1.5)
send("read -t 5 v; echo got:$v\n", 0.3)
send("typed-line\n", 0.6)
send("exit 0\n", 1.0)
_, status = os.waitpid(pid, 0)
text = out.decode(errors="replace").replace("\r", "")
failed = 0
for marker in ["33 101", "WINCH", "after-ctrl-c 130", "Stopped", "sleep 101 &", "Terminated", "killed", "hello", "True True", "got:typed-line"]:
    found = marker in text
    failed += not found
    print(("ok   " if found else "MISS ") + marker)
code = os.waitstatus_to_exitcode(status)
print("exit status", code)
sys.exit(1 if failed or code != 0 else 0)
