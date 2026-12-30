package com.chinazhouwy.reference;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.UUID;
import static org.springframework.http.HttpStatus.*;

@Service
public class Workspace {
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final String NOW = "cast(extract(epoch from current_timestamp)*1000 as bigint)";
    private final JdbcTemplate sql;

    public Workspace(JdbcTemplate sql) {
        this.sql = sql;
    }

    static String id() { return UUID.randomUUID().toString(); }
    long now() { return sql.queryForObject("select " + NOW, Long.class); }

    static String text(String s, int max) {
        if (s == null || s.isBlank() || s.length() > max || s.indexOf(0) >= 0)
            throw new ResponseStatusException(BAD_REQUEST, "请输入 1 到 " + max + " 个字符");
        return s;
    }

    static String fileName(String name) {
        if (!text(name, 160).matches("(?i)[^/\\\\\\p{Cntrl}]+[.](txt|md|csv|json|log)"))
            throw new ResponseStatusException(BAD_REQUEST, "仅支持 txt、md、csv、json、log 文本文件");
        return name;
    }

    void room(String id) {
        if (sql.queryForObject("select count(*) from rooms where id=?", Integer.class, id) != 1)
            throw new ResponseStatusException(NOT_FOUND, "会话不存在");
    }

    /** 支持一次性上海本地时间，或以 0 秒开头的 Spring Cron。错过的周期合并为一次。 */
    static long next(String schedule, long now) {
        try {
            var current = Instant.ofEpochMilli(now).atZone(ZONE);
            if (schedule.startsWith("0 ")) {
                var next = CronExpression.parse(schedule).next(current);
                if (next != null) return next.toInstant().toEpochMilli();
            } else {
                var date = LocalDateTime.parse(schedule).atZone(ZONE);
                if (date.isAfter(current)) return date.toInstant().toEpochMilli();
            }
        } catch (DateTimeException | IllegalArgumentException e) {
            throw new ResponseStatusException(BAD_REQUEST, "请检查时间或六段 Cron 表达式", e);
        }
        throw new ResponseStatusException(BAD_REQUEST, "没有未来的执行时间");
    }

    public String schedule(String room, String schedule, String instruction) {
        long now = now();
        String id = id();
        sql.update("insert into jobs values(?,?,?,?,?,true,?)", id,room,text(instruction,4000),
                text(schedule,120), next(schedule,now),now);
        return id;
    }

    public String save(String room, String name, String body, String run) {
        String id = id();
        sql.update("insert into assets values(?,?,?,?,?,?)",id,room,fileName(name),text(body,500000),now(),run);
        return id;
    }

    @Transactional
    public void decide(String room, String draft, boolean yes) {
        var rows = sql.queryForList("""
                select d.* from drafts d where d.room=? and d.id=? and d.status='PENDING'
                and exists(select 1 from work w where w.id=d.work_id and w.status='DONE') for update
                """,room,draft);
        if (rows.isEmpty()) throw new ResponseStatusException(CONFLICT,"申请不存在或已处理");
        var d = rows.get(0);
        if (yes) {
            String body = (String)d.get("body");
            String title = (String)d.get("title");
            switch ((String)d.get("kind")) {
                case "TASK" -> schedule(room,title,body);
                case "FILE" -> save(room,title,body,(String)d.get("work_id"));
                case "MEMORY" -> sql.update("update rooms set memory=? where id=?",text(body,4000),room);
                default -> throw new IllegalStateException("未知申请类型");
            }
        }
        sql.update("update drafts set status=? where id=?",yes?"APPROVED":"REJECTED",draft);
    }
}
