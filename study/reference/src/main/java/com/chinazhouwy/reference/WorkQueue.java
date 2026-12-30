package com.chinazhouwy.reference;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static com.chinazhouwy.reference.Workspace.*;

/** 短事务负责数据库状态，外部模型调用绝不占用数据库事务。 */
@Service
public class WorkQueue {
    public record Run(long seq,String id,String room,String kind,String question,boolean search,
                      String owner,long epoch,int attempts,String progress) {}
    private final JdbcTemplate sql;
    private final Workspace workspace;
    private final String worker = id();

    public WorkQueue(JdbcTemplate sql, Workspace workspace) {
        this.sql = sql;
        this.workspace = workspace;
    }

    @Transactional
    public void fireDue() {
        long now = workspace.now();
        for (var job : sql.queryForList("select * from jobs where enabled and due<=? order by due limit 12 for update", now)) {
            String expression = (String)job.get("schedule");
            boolean repeat = expression.startsWith("0 ");
            long due = (long)job.get("due");
            sql.update("update jobs set enabled=?,due=? where id=?",repeat,repeat?next(expression,now):due,job.get("id"));
            sql.update("insert into work(id,room,kind,question,job,created,due) values(?,?,'TIMER',?,?,?,?)",
                    job.get("id")+":"+due,job.get("room"),job.get("instruction"),job.get("id"),now,now);
        }
    }

    // 同会话聊天按提交顺序串行。定时任务不读聊天短期历史。
    @Transactional
    public Run claim() {
        long now = workspace.now();
        var candidates = sql.queryForList("""
                select w.id from work w where
                ((w.status='READY' and w.due<=?) or (w.status='RUNNING' and w.expires<=?))
                and (w.kind<>'CHAT' or not exists(select 1 from work p where p.room=w.room and p.kind='CHAT'
                     and p.seq<w.seq and p.status in ('READY','RUNNING')))
                order by w.due,w.seq limit 4
                """,String.class,now,now);
        for (String key:candidates) {
            int changed = sql.update("""
                    update work set status='RUNNING',owner=?,epoch=epoch+1,attempts=attempts+1,expires=?,failure=null
                    where id=? and ((status='READY' and due<=?) or (status='RUNNING' and expires<=?))
                    """,worker,now+45000,key,now,now);
            if (changed == 0) continue;
            Run run = sql.queryForObject("select * from work where id=?", (r,i)->new Run(r.getLong("seq"),key,
                    r.getString("room"),r.getString("kind"),r.getString("question"),r.getBoolean("search"),
                    worker,r.getLong("epoch"),r.getInt("attempts"),r.getString("progress")),key);
            audit(run,"获取执行权","第 "+run.attempts()+" 次，代次 "+run.epoch());
            return run;
        }
        return null;
    }

    private static final String OWNED = " where id=? and owner=? and epoch=? and status='RUNNING' and expires>"+NOW;
    public boolean renew(Run r) {
        return sql.update("update work set expires="+NOW+"+45000"+OWNED,r.id(),worker,r.epoch())==1;
    }

    public void checkpoint(Run r,String steps) {
        if (sql.update("update work set progress=?"+OWNED,steps,r.id(),worker,r.epoch())!=1)
            throw new IllegalStateException("执行权已失效");
        audit(r,"计划",steps);
    }

    public void audit(Run r,String phase,String detail) {
        sql.update("insert into audit(run_id,epoch,phase,detail,created) values(?,?,?,?,?)",
                r.id(),r.epoch(),phase,detail.substring(0,Math.min(600,detail.length())),workspace.now());
    }

    @Transactional
    public void finish(Run r,BotAgents.Result result) {
        long now = workspace.now();
        int n = sql.update("update work set status='DONE',answer=?,finished=?"+OWNED,
                text(result.answer(),200000),now,r.id(),worker,r.epoch());
        if (n==0) throw new IllegalStateException("提交时执行权已失效");
        var draft=result.draft();
        if (draft!=null) sql.update("insert into drafts(id,room,work_id,kind,title,body,created) values(?,?,?,?,?,?,?)",
                id(),r.room(),r.id(),draft.kind(),draft.title(),draft.body(),now);
        if (result.summary()!=null)
            sql.update("update rooms set summary=?,cursor_id=? where id=?",result.summary(),result.cursor(),r.room());
        if (result.export()!=null) workspace.save(r.room(),"会话记录-"+r.seq()+".csv",result.export(),r.id());
        if (!r.kind().equals("CHAT")) sql.update("insert into outbox(id,room,note,created) values(?,?,?,?)",
                r.id(),r.room(),r.kind().equals("EXPORT")?"会话导出完成":"定时任务完成",now);
        audit(r,"提交",draft==null?"已完成":"已生成待确认申请");
    }

    @Transactional
    public void failure(Run r,String reason,boolean retryable) {
        boolean retry = retryable && r.attempts()<3;
        long due = workspace.now()+ (3000L << Math.min(r.attempts(),4))+ThreadLocalRandom.current().nextLong(1500);
        if(sql.update("update work set status=?,failure=?,due=?"+OWNED,
                retry?"READY":"FAILED",reason,due,r.id(),worker,r.epoch())==1) {
            audit(r,retry?"稍后重试":"失败",reason);
        }
    }

    /** 站内通知与回执在同一数据库，唯一业务 ID 保护投递。 */
    @Transactional
    public void publish() {
        List<String> ids=sql.queryForList("select id from outbox where not published limit 20 for update",String.class);
        for(String key:ids) {
            sql.update("merge into inbox key(id) select id,room,note,created from outbox where id=?",key);
            sql.update("update outbox set published=true where id=?",key);
        }
    }
}
