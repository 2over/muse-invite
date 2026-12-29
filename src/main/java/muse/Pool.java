package muse;

import com.google.gson.*;
import org.springframework.stereotype.Component;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Instant;
import java.util.UUID;

@Component
final class Pool {
    private final DataSource source;
    private static final int QUEUE_COUNT = 3;
    private static final String ACTIVE = "fails<2 AND GREATEST(added,good)>?";
    private static final String HELD = "EXISTS "
        + "(SELECT 1 FROM claims h WHERE h.code=codes.code AND result IS NULL AND started>?)";
    private static final String FREE = ACTIVE + " AND NOT " + HELD;
    private static final String QUEUE_ORDER = "last,added,code";

    Pool(DataSource source) throws SQLException {
        this.source = source;
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS codes (code VARCHAR(12) PRIMARY KEY, owner CHAR(48) NOT NULL,"
                + " added BIGINT NOT NULL, last BIGINT NOT NULL, fails INT NOT NULL DEFAULT 0, good BIGINT NOT NULL DEFAULT 0,"
                + " queue_id TINYINT UNSIGNED NOT NULL DEFAULT 1, INDEX queue_order(last,added),"
                + " INDEX queue_rank(queue_id,last,added), INDEX shares(owner,added)) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin");
            if ("0".equals(scalar(c,"SELECT COUNT(*) FROM information_schema.columns"
                    + " WHERE table_schema=DATABASE() AND table_name='codes' AND column_name='queue_id'"))) {
                try {
                    s.execute("ALTER TABLE codes ADD COLUMN queue_id TINYINT UNSIGNED NOT NULL DEFAULT 1,"
                        + " ADD INDEX queue_rank(queue_id,last,added)");
                } catch (SQLException ex) {
                    // Another instance may have completed the same upgrade.
                    if (ex.getErrorCode() != 1060) throw ex;
                }
            }
            s.execute("CREATE TABLE IF NOT EXISTS claims (ticket VARCHAR(64) PRIMARY KEY, code VARCHAR(12) NOT NULL,"
                + " client CHAR(48) NOT NULL, started BIGINT NOT NULL, result VARCHAR(4), ended BIGINT,"
                + " INDEX history(code,started), INDEX visitors(client,started), INDEX recent(result,ended))"
                + " ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin");
            s.execute("CREATE TABLE IF NOT EXISTS muse_queue (id INT PRIMARY KEY, position BIGINT NOT NULL) ENGINE=InnoDB");
            s.execute("INSERT IGNORE INTO muse_queue(id,position) SELECT 1,COALESCE(MAX(last),0) FROM codes");
        }
    }

    private Connection open() throws SQLException {
        return source.getConnection();
    }

    private long nextPosition(Connection c) throws SQLException {
        update(c, "UPDATE muse_queue SET position=position+1 WHERE id=1");
        return Long.parseLong(scalar(c, "SELECT position FROM muse_queue WHERE id=1"));
    }

    private static PreparedStatement prepare(Connection c,String sql,Object... args) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        for(int i=0;i<args.length;i++) p.setObject(i+1,args[i]);
        return p;
    }

    private static String scalar(Connection c,String sql,Object... args) throws SQLException {
        try(PreparedStatement p=prepare(c,sql,args); ResultSet r=p.executeQuery()){
            return r.next()?r.getString(1):null;
        }
    }

    private static int update(Connection c,String sql,Object... args) throws SQLException {
        try(PreparedStatement p=prepare(c,sql,args)){ return p.executeUpdate(); }
    }

    private static JsonObject message(String key,String value){
        JsonObject j=new JsonObject();
        j.addProperty(key,value);
        return j;
    }

    private static String field(JsonObject j,String name){
        JsonElement e=j.get(name);
        return e!=null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()?e.getAsString():"";
    }

    private static int queueId(JsonObject body) {
        if (!body.has("queue")) return 1;
        JsonElement value = body.get("queue");
        if (!value.isJsonPrimitive()) return 0;
        for (int id = 1; id <= QUEUE_COUNT; id++) {
            if (Integer.toString(id).equals(value.getAsString())) return id;
        }
        return 0;
    }

    JsonObject request(String path,JsonObject body,String user) throws SQLException {
        try(Connection c=open()){
            if(path.equals("/status")) return status(c,Instant.now().getEpochSecond());
            if(path.equals("/queue")) return queuePosition(c,field(body,"code"),Instant.now().getEpochSecond());
            int queue = queueId(body);
            if (queue == 0) return message("error","请选择有效的队列");
            c.setAutoCommit(false);
            try {
                // Serialize queue changes across all application instances.
                if (scalar(c, "SELECT id FROM muse_queue WHERE id=1 FOR UPDATE") == null)
                    throw new SQLException("Missing queue row");
                long now=Instant.now().getEpochSecond();
                JsonObject response;
                switch(path){
                    case "/add": response=add(c,user,field(body,"code"),queue,now); break;
                    case "/claim": response=claim(c,user,queue,now); break;
                    case "/report": response=report(c,user,field(body,"ticket"),field(body,"result"),now); break;
                    default: response=message("error","未知操作");
                }
                c.commit();
                return response;
            } catch(SQLException | RuntimeException ex){
                c.rollback();
                throw ex;
            }
        }
    }

    private JsonObject status(Connection c,long now) throws SQLException {
        JsonObject out=new JsonObject();
        JsonArray queues = new JsonArray();
        for (int id = 1; id <= QUEUE_COUNT; id++) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id",id);
            entry.addProperty("total",0);
            entry.addProperty("free",0);
            queues.add(entry);
        }
        long free = 0;
        String sql = "SELECT queue_id, COUNT(*) AS total, SUM(NOT " + HELD + ") AS available"
            + " FROM codes WHERE " + ACTIVE + " GROUP BY queue_id";
        try (PreparedStatement p = prepare(c,sql,now-180,now-14*86400); ResultSet r = p.executeQuery()) {
            while (r.next()) {
                JsonObject entry = queues.get(r.getInt("queue_id")-1).getAsJsonObject();
                entry.addProperty("total",r.getLong("total"));
                entry.addProperty("free",r.getLong("available"));
                free += r.getLong("available");
            }
        }
        out.add("queues",queues);
        out.addProperty("count",free);
        out.addProperty("success",Long.parseLong(scalar(c,"SELECT count(*) FROM claims WHERE result='ok'")));
        JsonArray list=new JsonArray();
        try(Statement s=c.createStatement(); ResultSet r=s.executeQuery(
                "SELECT code FROM claims WHERE result='ok' ORDER BY ended DESC,ticket DESC LIMIT 5")){
            while (r.next()) {
                String code = r.getString(1);
                list.add(code.substring(0, 1) + "••••" + code.substring(code.length() - 1));
            }
        }
        out.add("recent",list);
        return out;
    }

    private JsonObject queuePosition(Connection c,String code,long now) throws SQLException {
        if(!code.matches("[A-Za-z0-9]{4,12}")) return message("error","请输入 4 至 12 位英文字母或数字");
        String sql = "SELECT c.queue_id,rank_no,total,held, "
            + "(SELECT COUNT(*) FROM claims WHERE code=c.code AND result='ok') AS successes "
            + "FROM codes c LEFT JOIN (SELECT code,queue_id, "
            + "ROW_NUMBER() OVER (PARTITION BY queue_id ORDER BY " + QUEUE_ORDER + ") AS rank_no, "
            + "COUNT(*) OVER (PARTITION BY queue_id) AS total, " + HELD + " AS held FROM codes WHERE " + ACTIVE
            + ") ranked ON ranked.code=c.code WHERE c.code=?";
        try(PreparedStatement p=prepare(c,sql,now-180,now-14*86400,code);
            ResultSet r=p.executeQuery()){
            if(!r.next()) return message("message","未找到该邀请码，请检查输入。");
            JsonObject out=new JsonObject();
            out.addProperty("successes",r.getLong("successes"));
            if(r.getObject("rank_no")==null){
                out.addProperty("message","该邀请码已暂停分发或退出队列。");
                return out;
            }
            out.addProperty("queue",r.getInt("queue_id"));
            out.addProperty("position",r.getLong("rank_no"));
            out.addProperty("total",r.getLong("total"));
            out.addProperty("held",r.getBoolean("held"));
            return out;
        }
    }

    private JsonObject add(Connection c,String user,String code,int queue,long now) throws SQLException {
        if(!code.matches("[A-Za-z0-9]{4,12}")) return message("error","请输入 4 至 12 位英文字母或数字");
        if(Integer.parseInt(scalar(c,"SELECT count(*) FROM codes WHERE owner=? AND added>?",user,now-3600))>=5)
            return message("error","每小时最多分享 5 个码");
        int rows=update(c,"INSERT IGNORE INTO codes(code,owner,added,last,queue_id) VALUES(?,?,?,?,?)",
            code,user,now,nextPosition(c),queue);
        return rows==0?message("error","这个邀请码已收录，请勿重复提交"):message("message","已加入队列 "+queue+" 的队尾，谢谢分享！");
    }

    private JsonObject allocation(Connection c,String code,String ticket,long left,int queue) throws SQLException {
        JsonObject out=message("code",code);
        out.addProperty("ticket",ticket);
        out.addProperty("left",left);
        out.addProperty("queue",queue);
        out.addProperty("successes",Long.parseLong(scalar(c,
            "SELECT COUNT(*) FROM claims WHERE code=? AND result='ok'",code)));
        return out;
    }

    private JsonObject claim(Connection c,String user,int queue,long now) throws SQLException {
        try(PreparedStatement p=prepare(c,"SELECT code,ticket,started,queue_id FROM claims JOIN codes USING(code)"
                +" WHERE client=? AND started>? AND result IS NULL",user,now-180);
            ResultSet r=p.executeQuery()){
            if(r.next()) return allocation(c,r.getString(1),r.getString(2),r.getLong(3)+180-now,r.getInt(4));
        }
        if(Integer.parseInt(scalar(c,"SELECT count(*) FROM claims WHERE client=? AND started>?",user,now-3600))>=10)
            return message("error","每小时最多领取 10 次，请稍后再试");
        String code=scalar(c,"SELECT code FROM codes WHERE queue_id=? AND "+FREE+" AND owner!=? AND NOT EXISTS "
            +"(SELECT 1 FROM claims h WHERE h.code=codes.code AND client=? AND started>?) ORDER BY "+QUEUE_ORDER+" LIMIT 1",
            queue,now-14*86400,now-180,user,user,now-86400);
        if(code==null) return message("error","本队列暂无新码可领，可换个队列试试。");
        String ticket=UUID.randomUUID().toString();
        update(c,"UPDATE codes SET last=? WHERE code=?",nextPosition(c),code);
        update(c,"INSERT INTO claims(ticket,code,client,started) VALUES(?,?,?,?)",ticket,code,user,now);
        return allocation(c,code,ticket,180,queue);
    }

    private JsonObject report(Connection c,String user,String ticket,String result,long now) throws SQLException {
        if(!result.matches("ok|bad|skip")) return message("error","请选择兑换结果");
        String code=scalar(c,"SELECT code FROM claims WHERE client=? AND ticket=? AND result IS NULL AND started>?",user,ticket,now-180);
        if(code==null) return message("error","已反馈或领取已过期");
        update(c,"UPDATE claims SET result=?,ended=? WHERE ticket=?",result,now,ticket);
        if(result.equals("ok")) update(c,"UPDATE codes SET good=?,fails=0 WHERE code=?",now,code);
        if(result.equals("bad")) update(c,"UPDATE codes SET fails=fails+1 WHERE code=?",code);
        return message("message",result.equals("skip")?"已归还码池":"反馈已记录，谢谢！");
    }
}
