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
    private static final String FREE = "fails<2 AND GREATEST(added,good)>? AND NOT EXISTS "
        + "(SELECT 1 FROM claims h WHERE h.code=codes.code AND result IS NULL AND started>?)";

    Pool(DataSource source) throws SQLException {
        this.source = source;
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS codes (code VARCHAR(12) PRIMARY KEY, owner CHAR(48) NOT NULL,"
                + " added BIGINT NOT NULL, last BIGINT NOT NULL, fails INT NOT NULL DEFAULT 0, good BIGINT NOT NULL DEFAULT 0,"
                + " INDEX queue_order(last,added), INDEX shares(owner,added)) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin");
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

    JsonObject request(String path,JsonObject body,String user) throws SQLException {
        try(Connection c=open()){
            if(path.equals("/status")) return status(c,Instant.now().getEpochSecond());
            c.setAutoCommit(false);
            try {
                // Serialize queue changes across all application instances.
                if (scalar(c, "SELECT id FROM muse_queue WHERE id=1 FOR UPDATE") == null)
                    throw new SQLException("Missing queue row");
                long now=Instant.now().getEpochSecond();
                JsonObject response;
                switch(path){
                    case "/add": response=add(c,user,field(body,"code"),now); break;
                    case "/claim": response=claim(c,user,now); break;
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
        out.addProperty("count",Long.parseLong(scalar(c,"SELECT count(*) FROM codes WHERE "+FREE,now-14*86400,now-180)));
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

    private JsonObject add(Connection c,String user,String code,long now) throws SQLException {
        if(!code.matches("[A-Za-z0-9]{4,12}")) return message("error","请输入 4 至 12 位英文字母或数字");
        if(Integer.parseInt(scalar(c,"SELECT count(*) FROM codes WHERE owner=? AND added>?",user,now-3600))>=5)
            return message("error","每小时最多分享 5 个码");
        int rows=update(c,"INSERT IGNORE INTO codes(code,owner,added,last) VALUES(?,?,?,?)",code,user,now,nextPosition(c));
        return rows==0?message("error","这个邀请码已收录，请勿重复提交"):message("message","已加入队尾，谢谢分享！");
    }

    private JsonObject allocation(String code,String ticket,long left){
        JsonObject out=message("code",code);
        out.addProperty("ticket",ticket);
        out.addProperty("left",left);
        return out;
    }

    private JsonObject claim(Connection c,String user,long now) throws SQLException {
        try(PreparedStatement p=prepare(c,"SELECT code,ticket,started FROM claims WHERE client=? AND started>? AND result IS NULL",user,now-180);
            ResultSet r=p.executeQuery()){
            if(r.next()) return allocation(r.getString(1),r.getString(2),r.getLong(3)+180-now);
        }
        if(Integer.parseInt(scalar(c,"SELECT count(*) FROM claims WHERE client=? AND started>?",user,now-3600))>=10)
            return message("error","每小时最多领取 10 次，请稍后再试");
        String code=scalar(c,"SELECT code FROM codes WHERE "+FREE+" AND owner!=? AND NOT EXISTS "
            +"(SELECT 1 FROM claims h WHERE h.code=codes.code AND client=? AND started>?) ORDER BY last,added,code LIMIT 1",
            now-14*86400,now-180,user,user,now-86400);
        if(code==null) return message("error","暂无新码可领。自己分享的码和 24 小时内领过的码会跳过。");
        String ticket=UUID.randomUUID().toString();
        update(c,"UPDATE codes SET last=? WHERE code=?",nextPosition(c),code);
        update(c,"INSERT INTO claims(ticket,code,client,started) VALUES(?,?,?,?)",ticket,code,user,now);
        return allocation(code,ticket,180);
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
