package com.chinazhouwy.reference;

import org.apache.ibatis.annotations.Select;
import java.util.List;
import java.util.Map;

/** 读取页面投影，正文下载另走房间和文件 ID 双条件。 */
public interface WorkspaceMapper {
    @Select("select id,title,created from rooms order by created desc")
    List<Map<String,Object>> rooms();

    @Select("""
            select id,seq,kind,question,status,answer,failure,created,finished,attempts,epoch,progress
            from work where room=#{room} order by seq desc limit 100
            """)
    List<Map<String,Object>> runs(String room);

    @Select("select id,instruction,schedule,due,enabled from jobs where room=#{room} order by created desc")
    List<Map<String,Object>> jobs(String room);

    @Select("select id,name,length(body) as size,created from assets where room=#{room} order by created desc")
    List<Map<String,Object>> files(String room);

    @Select("""
            select d.id,d.kind,d.title,d.body,d.created from drafts d join work w on w.id=d.work_id
            where d.room=#{room} and d.status='PENDING' and w.status='DONE' order by d.created desc
            """)
    List<Map<String,Object>> drafts(String room);
}
