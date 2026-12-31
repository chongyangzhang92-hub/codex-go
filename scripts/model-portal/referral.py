"""Same-origin portal. DB role can only enroll, bind and read the verified member's summary."""
import http.client
import http.server
import json
import os
import re
import subprocess
import threading

SITE = 'https://api.solnext.app'
LIMIT = threading.BoundedSemaphore(12)

def identity(header,port=19479):
    web = re.fullmatch(r'Bearer go_web_[0-9a-f]{64}',header)
    if not web and not re.fullmatch(r'Bearer sol_sess_[0-9a-f]{48}',header):
        return None
    endpoint = 'web/auth/me' if web else 'status'
    con = http.client.HTTPConnection('127.0.0.1',port,timeout=8)
    try:
        con.request('GET','/v1/models-service/'+endpoint,headers={
            'Authorization':header,'Host':'api.solnext.app','Origin':SITE})
        response = con.getresponse()
        if response.status==401 and web and port==19479 and os.environ.get('LEGACY_UNTIL'):
            import time
            if time.time() < int(os.environ['LEGACY_UNTIL']):
                return identity(header,19467)
        if response.status in (401,403):
            return None
        if response.status != 200:
            raise RuntimeError('verification unavailable')
        obj = json.loads(response.read(160000))
        if web:
            obj = obj['data']
            if obj.get('status')!='active' or obj.get('role')!='user':
                return None
            uid = obj['id']
        else:
            if not obj.get('linked'):
                return None
            uid = obj['sub2_user_id']
        if type(uid) is int and 0<uid<2**63:
            return uid
    finally:
        con.close()

def panel(uid, code=None):
    if type(uid) is not int or not 0 < uid < 2**63:
        raise ValueError('missing user')
    args = ['/usr/bin/psql','-XAtqw','-v','ON_ERROR_STOP=1','-f','-']
    # psql's quoted parameters handle literal escaping. Keep tokens out of argv and logs.
    param = 'NULL'
    if code is not None:
        if not isinstance(code,str) or not re.fullmatch('[A-Z0-9]{12}',code):
            raise ValueError('invalid code')
        param = ":'invitation'"
    command = ("\\set user_id %d\n" % uid)
    if code:
        command += "\\set invitation " + code + "\n"
    command += "select go_ref.panel(:'user_id'::bigint," + param + ");"
    p = subprocess.run(args,input=command,text=True,capture_output=True,timeout=6,check=True)
    return json.loads(p.stdout.strip() or 'null')

class Request(http.server.BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def reply(self,code,obj):
        body = json.dumps(obj,separators=(',',':')).encode()
        self.send_response(code)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(body)))
        self.send_header('Cache-Control','private, no-store')
        self.end_headers()
        self.wfile.write(body)

    def handle_request(self):
        write = self.command=='POST'
        if self.path != ('/go/referral/bind' if write else '/go/referral'):
            return self.reply(404,{})
        if self.headers.get('Host')!='api.solnext.app' or (write and self.headers.get('Origin')!=SITE):
            return self.reply(403,{})
        headers=self.headers.get_all('Authorization') or []
        if len(headers)!=1:
            return self.reply(401,{})
        if not LIMIT.acquire(False):
            return self.reply(429,{})
        try:
            code=None
            if write:
                n=self.headers.get('Content-Length','')
                if not n.isdigit() or not 1<=int(n)<=128 or self.headers.get_content_type()!='application/json':
                    return self.reply(400,{})
                try:
                    pairs=json.loads(self.rfile.read(int(n)),object_pairs_hook=lambda parts:tuple(parts))
                    if not isinstance(pairs,tuple) or len(pairs)!=1 or pairs[0][0]!='code':
                        raise ValueError()
                    code=pairs[0][1]
                    if not isinstance(code,str) or not re.fullmatch('[A-Z0-9]{12}',code):
                        raise ValueError()
                except ValueError:
                    return self.reply(400,{'error':'invalid_or_ineligible'})
            uid=identity(headers[0])
            if uid is None:
                return self.reply(401,{})
            result=panel(uid,code)
            if result is None:
                return self.reply(409,{'error':'invalid_or_ineligible'})
            return self.reply(200,result)
        except (BrokenPipeError,ConnectionResetError):
            pass
        except Exception:
            return self.reply(503,{'error':'temporarily_unavailable'})
        finally:
            LIMIT.release()

    do_GET=do_POST=handle_request

if __name__=='__main__':
    http.server.ThreadingHTTPServer(('127.0.0.1',19480),Request).serve_forever()
