package com.chinazhouwy.reference;

import com.chinazhouwy.feishubot.config.ModelConfig;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.chinazhouwy.reference.Workspace.*;
import static org.springframework.http.HttpStatus.*;

@RestController
public class AssistantApi {
    private final Workspace workspace;
    private final JdbcTemplate sql;
    private final WorkspaceMapper mapper;
    private final ModelConfig model;

    public AssistantApi(Workspace workspace,JdbcTemplate sql,WorkspaceMapper mapper,ModelConfig model) {
        this.workspace=workspace;
        this.sql=sql;
        this.mapper=mapper;
        this.model=model;
    }

    @GetMapping(value="/",produces="text/html;charset=UTF-8")
    public ClassPathResource home(){ return new ClassPathResource("reference/index.html"); }

    @GetMapping(value="/guide",produces="text/plain;charset=UTF-8")
    public ClassPathResource guide() { return new ClassPathResource("reference/guide.md"); }

    @GetMapping("/api/{room}")
    public Map<String,Object> state(@PathVariable String room) {
        workspace.room(room);
        return Map.of("rooms",mapper.rooms(),"room",sql.queryForMap("select id,title,memory from rooms where id=?",room),
                "model",model.model(),"jobs",mapper.jobs(room),"runs",mapper.runs(room),
                "files",mapper.files(room),"drafts",mapper.drafts(room),
                "notes",sql.queryForList("select * from inbox where room=? order by created desc limit 10",room),
                "events",sql.queryForList("""
                    select a.run_id,a.phase,a.detail,a.epoch,a.created from audit a join work w on w.id=a.run_id
                    where w.room=? order by a.seq desc limit 80
                    """,room));
    }

    @GetMapping("/api/{room}/download/{key}")
    public ResponseEntity<byte[]> download(@PathVariable String room,@PathVariable String key) {
        var rows=sql.queryForList("select name,body from assets where room=? and id=?",room,key);
        if(rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND,"文件不存在");
        var row=rows.get(0);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Disposition",ContentDisposition.attachment()
                        .filename((String)row.get("name"),StandardCharsets.UTF_8).build().toString())
                .body(((String)row.get("body")).getBytes(StandardCharsets.UTF_8));
    }

    public record Command(String key,String title,String body,Boolean search) {
        boolean online() { return Boolean.TRUE.equals(search); }
    }

    @PostMapping(value="/api/{room}/{action}",headers="X-Assistant=1",consumes="application/json")
    public Map<String,String> act(@PathVariable String room,@PathVariable String action,@RequestBody Command input) {
        workspace.room(room);
        String key=input.key();
        long now=workspace.now();
        switch(action) {
            case "create" -> {
                key=id();
                sql.update("insert into rooms(id,title,created) values(?,?,?)",key,text(input.title(),100),now);
            }
            case "memory" -> {
                String body=input.body();
                if(body==null || body.length()>4000) throw new ResponseStatusException(BAD_REQUEST,"偏好最多 4000 字");
                sql.update("update rooms set memory=? where id=?",body,room);
            }
            case "upload" -> key=workspace.save(room,input.title(),input.body(),null);
            case "deleteFile" -> changed(sql.update("delete from assets where room=? and id=?",room,key));
            case "schedule" -> key=workspace.schedule(room,input.title(),input.body());
            case "deleteJob" -> changed(sql.update("delete from jobs where room=? and id=?",room,key));
            case "pause" -> changed(sql.update("update jobs set enabled=false where room=? and id=? and enabled",room,key));
            case "resume" -> {
                var rules=sql.queryForList("select schedule from jobs where room=? and id=?",String.class,room,key);
                if(rules.isEmpty()) throw new ResponseStatusException(NOT_FOUND,"任务不存在");
                changed(sql.update("update jobs set enabled=true,due=? where room=? and id=? and not enabled",
                        next(rules.get(0),now),room,key));
            }
            case "run" -> {
                var rows=sql.queryForList("select instruction from jobs where room=? and id=?",String.class,room,key);
                if(rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND,"任务不存在");
                String run=id();
                sql.update("insert into work(id,room,kind,question,job,created,due) values(?,?,'TIMER',?,?,?,?)",
                        run,room,rows.get(0),key,now,now);
                key=run;
            }
            case "approve","reject" -> workspace.decide(room,key,action.equals("approve"));
            case "retry" -> changed(sql.update("""
                    update work set status='READY',due=?,attempts=0,failure=null
                    where room=? and id=? and status='FAILED' and kind<>'CHAT'
                    """,now,room,key));
            case "chat","export" -> {
                if(key==null || !key.matches("[0-9a-f-]{36}")) throw new ResponseStatusException(BAD_REQUEST,"需要请求 ID");
                String kind=action.equals("chat")?"CHAT":"EXPORT";
                String body=kind.equals("CHAT")?text(input.body(),12000):"导出会话记录";
                try {
                    sql.update("insert into work(id,room,kind,question,created,due,search) values(?,?,?,?,?,?,?)",
                            key,room,kind,body,now,now,input.online());
                } catch(DuplicateKeyException conflict) {
                    int same=sql.queryForObject("select count(*) from work where id=? and room=? and question=? and kind=? and search=?",
                            Integer.class,key,room,body,kind,input.online());
                    if(same!=1) throw new ResponseStatusException(CONFLICT,"请求 ID 已被其他操作占用");
                }
            }
            default -> throw new ResponseStatusException(NOT_FOUND,"未知操作");
        }
        return Map.of("id",Objects.toString(key,""));
    }

    private static void changed(int n) {
        if(n!=1) throw new ResponseStatusException(CONFLICT,"记录不存在或状态已变化，请刷新");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String,String>> error(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("error",e.getReason()));
    }
}
