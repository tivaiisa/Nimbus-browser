import sys, threading, random
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler

# args: port size_mb modes
# modes (через запятую):
#   norange   — игнорировать Range (200 на всё)
#   drop3     — каждый 3-й ответ обрывается на середине
#   limit4    — 429, если одновременно больше 4 запросов
#   mutate20  — с 20-го запроса файл меняется (новый ETag, другой контент)

PORT = int(sys.argv[1])
SIZE = int(sys.argv[2]) * 1024 * 1024
MODES = set(sys.argv[3].split(',')) if len(sys.argv) > 3 and sys.argv[3] else set()

def content(ver):
    return random.Random(1000 + ver).randbytes(SIZE)

state = {'ver': 1, 'reqs': 0, 'inflight': 0, 'peak': 0, 'drops': 0, 'r429': 0}
lock = threading.Lock()
DATA = {1: content(1)}

class H(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *a):
        pass

    def do_HEAD(self):
        self.handle_get(head=True)

    def do_GET(self):
        self.handle_get(head=False)

    def handle_get(self, head):
        with lock:
            state['reqs'] += 1
            state['inflight'] += 1
            state['peak'] = max(state['peak'], state['inflight'])
            if 'mutate20' in MODES and state['reqs'] == 5 and state['ver'] == 1:
                state['ver'] = 2
                DATA[2] = content(2)
            ver = state['ver']
            cur = state['inflight']
            reqno = state['reqs']
            drop = 'drop3' in MODES and reqno % 3 == 0
        try:
            if 'limit4' in MODES and cur > 4:
                with lock:
                    state['r429'] += 1
                    open('/tmp/p/tests/v390/429.log', 'a').write('429\n')
                self.send_response(429)
                self.send_header('Content-Length', '0')
                self.end_headers()
                return
            data = DATA[ver]
            total = len(data)
            etag = '"v%d"' % ver
            lm = 'Wed, 21 Oct 2026 07:28:00 GMT'
            rng = self.headers.get('Range')
            ifr = self.headers.get('If-Range')
            if 'norange' in MODES:
                rng = None
            if ifr and ifr != etag:
                rng = None  # ресурс изменился: полный ответ 200
            start, end, partial = 0, total - 1, False
            if rng and rng.startswith('bytes='):
                a, b = rng[6:].split('-')
                start = int(a) if a else 0
                end = min(int(b) if b else total - 1, total - 1)
                if start >= total:
                    self.send_response(416)
                    self.send_header('Content-Range', 'bytes */%d' % total)
                    self.send_header('Content-Length', '0')
                    self.end_headers()
                    return
                partial = True
            body = data[start:end + 1]
            self.send_response(206 if partial else 200)
            self.send_header('Accept-Ranges', 'bytes')
            self.send_header('ETag', etag)
            self.send_header('Last-Modified', lm)
            self.send_header('Content-Type', 'application/octet-stream')
            if partial:
                self.send_header('Content-Range', 'bytes %d-%d/%d' % (start, end, total))
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            if head:
                return
            if drop:
                self.wfile.write(body[:len(body) // 2])
                self.wfile.flush()
                with lock:
                    state['drops'] += 1
                self.close_connection = True
                return
            for i in range(0, len(body), 32768):
                self.wfile.write(body[i:i + 32768])
                if 'limit4' in MODES:
                    import time
                    time.sleep(0.02)   # медленно, чтобы соединения реально перекрывались
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            with lock:
                state['inflight'] -= 1

ThreadingHTTPServer.allow_reuse_address = True
srv = ThreadingHTTPServer(('127.0.0.1', PORT), H)
srv.daemon_threads = True
print('ready', PORT, SIZE, sorted(MODES), flush=True)
srv.serve_forever()
