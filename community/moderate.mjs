// Local administration only. Run under the community service account.
import {openStore} from './store.mjs';
process.umask(0o077);
const [operation='list',id]=process.argv.slice(2);
const store=openStore();
try{
  let result;
  switch(operation){
    case 'list':
      result=store.all('SELECT r.id,r.project,r.comment,r.reason,r.created,r.resolved,p.hidden,c.body FROM reports r LEFT JOIN projects p ON p.id=r.project LEFT JOIN comments c ON c.id=r.comment WHERE resolved IS NULL ORDER BY r.created');
      break;
    case 'resolve':
      result=store.run('UPDATE reports SET resolved=? WHERE id=?',Date.now(),id||'');
      break;
    case 'hide':
    case 'restore':
      result=store.run('UPDATE projects SET hidden=? WHERE id=?',operation==='hide'?1:0,id||'');
      break;
    case 'remove-comment':
      result=store.run('DELETE FROM comments WHERE id=?',id||'');
      break;
    default:throw Error('Expected list | resolve REPORT_ID | hide PROJECT_ID | restore PROJECT_ID | remove-comment COMMENT_ID');
  }
  if(result.changes===0)throw Error('No matching row');
  console.log(JSON.stringify(result,null,2));
}finally{store.db.close()}
