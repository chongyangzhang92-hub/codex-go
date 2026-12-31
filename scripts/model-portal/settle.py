"""Process only the operator's verified cash markers. No public endpoint or user-supplied amount."""
import subprocess
import sys
import re
import hashlib

def sql(command):
    p=subprocess.run(['/usr/bin/psql','-XAtqw','-v','ON_ERROR_STOP=1','-f','-'],
        text=True,input=command,capture_output=True,check=True,timeout=10)
    return p.stdout.strip()

def reference(value):
    if not re.fullmatch('[0-9]{16,40}',value):
        raise ValueError('invalid receipt number')
    return "'"+hashlib.sha256(('alipay:'+value).encode()).hexdigest()+"'"

def invalidate():
    # The durable outbox makes a cache outage retryable without a second credit.
    pending=sql("SELECT rid,payee FROM go_ref.entry WHERE invalidated_at IS NULL ORDER BY rid LIMIT 1000")
    if not pending:
        return
    import os,shlex
    from pathlib import Path
    conf={}
    for line in Path('/etc/cgmodels/panel.env').read_text().splitlines():
        if line.startswith("REDIS_"):
            k,raw=line.split("=",1)
            if shlex.split(raw):
                conf[k]=shlex.split(raw)[0]
    if conf['REDIS_HOST']!='127.0.0.1':
        raise RuntimeError("unexpected cache endpoint")
    groups={}
    for row in pending.splitlines():
        rid,uid=map(int,row.split('|'))
        groups.setdefault(uid,[]).append(rid)
    for uid,ids in groups.items():
        r=subprocess.run(['/usr/bin/redis-cli','-h','127.0.0.1','-p',conf['REDIS_PORT'],'-n',
            conf.get('REDIS_DB','0'),'--raw','DEL','billing:balance:'+str(uid)],
            env=dict(REDISCLI_AUTH=conf.get('REDIS_PASSWORD','')),capture_output=True,text=True,timeout=4,check=True)
        if r.stdout.strip() not in ('0','1'):
            raise RuntimeError("cache unavailable")
        sql("UPDATE go_ref.entry SET invalidated_at=clock_timestamp() WHERE rid IN ("+','.join(map(str,ids))+")")

def main():
    # The primary key of the Sub2 admin credit is independent of the Alipay transaction.
    # This also supports the manual reconciliation form via a private operator command.
    manual=sys.argv[1:]==["--verified"]
    if len(sys.argv)>1 and not manual:
        raise SystemExit("Only --verified accepts reconciled records through stdin")
    if manual:
        # A private alternative for Sub2 installations with no field for notes.
        record=sys.stdin.readline(180).split()
        if len(record) not in (4,5) or not all(re.fullmatch('[1-9][0-9]{0,18}',v) for v in record[:2]) or not re.fullmatch(r'-?[0-9]{1,12}(?:\.[0-9]{1,8})?',record[2]):
            raise SystemExit("Expected credit ID, user ID, exact signed USD principal, Alipay reference and optional original reference")
        rid,uid,principal,*numbers=record
        events=[[rid]+numbers]
    else:
        rows=sql("""SELECT r.id,r.notes FROM public.redeem_codes r
         JOIN go_ref.member m ON m.uid=r.used_by AND m.parent IS NOT NULL
         LEFT JOIN go_ref.entry e ON e.rid=r.id
         WHERE e.rid IS NULL AND r.type='admin_balance' AND r.status='used' AND r.created_at>=m.bound_at
          AND r.notes ~ '^GO-(PAY:[0-9]{16,40}|REFUND:[0-9]{16,40}:[0-9]{16,40})$'
         ORDER BY (r.value<0), r.id;""")
        events=[]
        for row in rows.splitlines():
            rid,note=row.split('|')
            events.append([rid]+note.split(':')[1:])
    failed=False
    for event in events:
        rid=int(event[0])
        args=[str(rid)]+[reference(v) for v in event[1:]]
        if manual:
            if len(args)==2:
                args.append("NULL")
            args.extend([uid,principal])
        outcome=sql("SELECT go_ref.apply("+','.join(args)+");")
        if outcome not in ('applied','duplicate'):
            failed=True
        print('reward event',rid,outcome)
    invalidate()
    if failed:
        raise SystemExit(1)

if __name__=='__main__':
    main()
