"""Disposable PostgreSQL integration test. Run as an unprivileged user with PostgreSQL 16 on PATH."""

from pathlib import Path as P
import subprocess as sp,tempfile,os,concurrent.futures
schema=P(__file__).resolve().with_name('referral.sql')
settle=schema.with_name('settle.py')
with tempfile.TemporaryDirectory(prefix='cg-refqa-') as work:
 def call(*args,stdin='',ok=True):
  p=sp.run(args,input=stdin,text=True,capture_output=True,timeout=28,cwd=work)
  if ok and p.returncode:raise RuntimeError(p.stderr[-220:])
  if not ok:assert p.returncode
  return p.stdout.strip()
 call('initdb','-D',work+'/data','--auth-local=trust','--auth-host=reject','-E','UTF8','--no-locale','-N')
 call('pg_ctl','-D',work+'/data','-l',work+'/db.log','-o',"-h '' -p 19559 -k "+work,'-w','start')
 try:
  def q(query,ok=True):
   return call('psql','-XwqAt','-v','ON_ERROR_STOP=1','-h',work,'-p','19559','-d','postgres',stdin=query,ok=ok)
  q("""CREATE ROLE go_ref_api;
   CREATE TABLE settings(key text,value text);
   CREATE TABLE users(id bigint PRIMARY KEY,role text default 'user',status text default 'active',deleted_at timestamptz,balance numeric(20,8) default 0,updated_at timestamptz);
   CREATE TABLE redeem_codes(id bigint PRIMARY KEY,used_by bigint,notes text,type text default 'admin_balance',status text default 'used',value numeric(20,8),used_at timestamptz default clock_timestamp(),created_at timestamptz default clock_timestamp());
   CREATE TABLE payment_orders(user_id bigint,order_type text,paid_at timestamptz);
   INSERT INTO users(id) SELECT generate_series(1,12);UPDATE users SET status='disabled' WHERE id=12;
  """)
  q(schema.read_text())
  def panel(i,extra=''):return "SET ROLE go_ref_api; SELECT go_ref.panel("+str(i)+extra+")"
  def code(i):return q(panel(i)+"->>'code';")
  def bind(i,c):return q(panel(i,",'"+c+"'")+"->>'ok'")=='true'
  a,b,c=code(1),code(2),code(3)
  assert len(a)==12 and code(1)==a and not code(12)
  assert not bind(1,a) and not bind(2,'1234567890XX') and bind(2,a) and bind(2,a) and not bind(2,c)
  assert bind(3,b) and not bind(1,c)
  with concurrent.futures.ThreadPoolExecutor(8) as pool:
   x,y=code(5),code(6)
   jobs=[pool.submit(bind,i,z) for i,z in [(5,y),(6,x)]]
   assert sum(j.result() for j in jobs)==1
   q("insert into redeem_codes(id,used_by,value) values (10,2,10),(11,2,1.00000005),(12,2,-1.5),(13,2,-8.5),(14,2,-1),(15,3,-5),(16,2,20),(17,4,29),(18,2,1);update redeem_codes set type='gift' where id=18;")
   assert not bind(4,c)
   def credit(i,ref,original=None):
    return q("select go_ref.apply(%s,repeat('%s',64),%s,used_by,value) from redeem_codes where id=%s"%(i,ref,"null" if original is None else "repeat('%s',64)"%original,i))
   attempts=list(pool.map(lambda _: credit(10,'a'),range(20)))
   assert attempts.count('applied')==1 and attempts.count('duplicate')==19
  assert credit(16,'a')=='conflict' and credit(10,'f')=='conflict'
  assert credit(11,'b')=='applied' and credit(18,'c')=='invalid'
  assert credit(12,'c','a')=='applied' and credit(15,'d','a')=='unmatched'
  assert q('select balance from users where id=1')=='0.95000001'
  assert credit(13,'e','a')=='applied' and credit(14,'f','a')=='excess'
  assert q('select balance from users where id=1')=='0.10000001'
  assert q('select count(*) from users where id<>1 and balance<>0')=='0'
  assert q(panel(1)+"->>'total'")=='0.10000001'
  q('SET ROLE go_ref_api; SELECT * FROM go_ref.entry',False)
  q("SET ROLE go_ref_api; SELECT go_ref.apply(16,repeat('f',64))",False)
  q('SET ROLE go_ref_api; UPDATE users SET balance=1',False)
  q("insert into redeem_codes(id,used_by,value,notes) values(21,2,2,'GO-PAY:1234567890123456'),(22,2,-2,'GO-REFUND:1234567890123457:1234567890123456');")
  assert credit(21,'f')=='verification_mismatch'
  assert q("select go_ref.apply(21,repeat('f',64))")=='verification_mismatch'
  os.environ.pop('PGHOSTADDR',None)
  os.environ.pop('PGSERVICE',None)
  os.environ.update(PGHOST=work,PGPORT='19559',PGDATABASE='postgres')
  for _ in range(2):
   out=call('python3','-I','-',stdin=settle.read_text().replace('    invalidate()', '    pass'))
  assert q('select count(*) from go_ref.entry')=='6'
  assert q('select balance from users where id=1')=='0.10000001'
  assert q("select go_ref.panel(1)->>'count'")=='1'
  q("insert into redeem_codes(id,used_by,value,notes) values(31,2,13,'GO-PAY:1234567890123333'),(32,9,19,'GO-PAY:1234567890123333');")
  assert q("select go_ref.apply(31,encode(sha256(convert_to('alipay:1234567890123333','UTF8')),'hex'))")=='conflict'
  q("insert into settings values ('affiliate_enabled','true')")
  assert credit(16,'f')=='native_rebate_enabled'
  print('PASS isolated PostgreSQL 16, user binding, parallel cycle, 20 concurrent credits, duplicate txn, two payments, partial/full/excess refund, wrong payer, gift, role isolation, exact numeric totals')
 finally:
  call('pg_ctl','-D',work+'/data','-w','stop')
