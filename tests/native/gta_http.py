import json
from http.server import BaseHTTPRequestHandler, HTTPServer

class Fixture(BaseHTTPRequestHandler):
    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert data == dict(source='en',target='tr',format='text',q=['The crimson lighthouse test 82749 is ready.'])
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps({'data':{'translations':[{'translatedText':'Kırmızı deniz feneri testi 82749 hazır.'}]}}).encode())

HTTPServer(('127.0.0.1',17827),Fixture).serve_forever()
