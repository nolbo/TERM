# Language runtimes with their own threads, signals and package managers:
# Node.js (libuv threads, child processes, HTTP, worker threads) with npm,
# and Python with venv and pip. Package installs need the network.
set -eu
export PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LC_ALL=C.UTF-8
rm -rf /tmp/rt && mkdir -p /tmp/rt && cd /tmp/rt
cat > app.js <<'J'
const fs = require('fs'), http = require('http'), cp = require('child_process');
const { Worker, isMainThread, parentPort } = require('worker_threads');
if (!isMainThread) {
  let sum = 0; for (let i = 0; i < 2e6; i++) sum += i % 7;
  parentPort.postMessage(sum);
} else {
  for (let i = 0; i < 200; i++) fs.writeFileSync(`f${i}.txt`, String(i));
  const total = fs.readdirSync('.').filter(f => f.endsWith('.txt')).map(f => +fs.readFileSync(f)).reduce((a, b) => a + b, 0);
  console.log('files', total);
  console.log('child', cp.execSync('echo $((6*7))').toString().trim());
  const workers = [0, 1, 2, 3].map(() => new Promise(r => new Worker(__filename).on('message', r)));
  Promise.all(workers).then(sums => {
    console.log('workers', sums.length, sums[0]);
    const server = http.createServer((q, s) => s.end('pong ' + q.url)).listen(0, '127.0.0.1', () => {
      http.get({ host: '127.0.0.1', port: server.address().port, path: '/x' }, res => {
        let body = ''; res.on('data', d => body += d); res.on('end', () => { console.log('http', body); server.close(); });
      });
    });
  });
}
J
node app.js
npm init -y >/dev/null
npm install --no-audit --no-fund --loglevel=error left-pad@1.3.0 >/dev/null 2>&1
node -e "console.log('npm', require('left-pad')('7', 3, '0'))"
python3 -m venv /tmp/rt/venv
/tmp/rt/venv/bin/pip install -q --disable-pip-version-check six==1.16.0 >/dev/null 2>&1
/tmp/rt/venv/bin/python -c "import six, sys; print('venv', six.__version__, sys.prefix)"
cd / && rm -rf /tmp/rt
