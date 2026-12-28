package muse;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import com.alibaba.druid.pool.DruidDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.*;

@SpringBootApplication(proxyBeanMethods = false)
public final class Main implements ApplicationRunner {
    private static final Pattern VISITOR=Pattern.compile("(?:^|; *)visitor=([a-f0-9]{48})(?:;|$)");
    private final Pool pool;
    private final byte[] page;
    private HttpServer server;
    private ExecutorService executor;

    public Main(Pool pool) throws IOException {
        this.pool = pool;
        try(InputStream in=Main.class.getResourceAsStream("/index.html")){
            page=read(in,1024*1024);
        }
    }

    private static byte[] read(InputStream in,int limit) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] buf=new byte[4096];
        int n;
        while((n=in.read(buf))!=-1){
            if(out.size()+n>limit) throw new IllegalArgumentException();
            out.write(buf,0,n);
        }
        return out.toByteArray();
    }

    private void handle(HttpExchange e) throws IOException {
        try {
            String path=e.getRequestURI().getPath();
            Headers h=e.getResponseHeaders();
            h.set("Cache-Control","no-store");
            h.set("X-Content-Type-Options","nosniff");
            Matcher m=VISITOR.matcher(String.valueOf(e.getRequestHeaders().getFirst("Cookie")));
            String user=m.find()?m.group(1):null;
            byte[] bytes;
            if("GET".equals(e.getRequestMethod()) && path.equals("/")){
                if(user==null){
                    user=(UUID.randomUUID().toString()+UUID.randomUUID()).replace("-","").substring(0,48);
                    h.set("Set-Cookie","visitor="+user+"; HttpOnly; SameSite=Strict; Path=/; Max-Age=2592000");
                }
                h.set("Content-Type","text/html; charset=utf-8");
                bytes=page;
            } else if("POST".equals(e.getRequestMethod()) && path.matches("/(status|add|claim|report|queue)")){
                if(user==null || !"application/json".equalsIgnoreCase(e.getRequestHeaders().getFirst("Content-Type"))){
                    e.sendResponseHeaders(403,-1);
                    return;
                }
                h.set("Content-Type","application/json; charset=utf-8");
                JsonElement input=JsonParser.parseString(new String(read(e.getRequestBody(),1024),StandardCharsets.UTF_8));
                if(!input.isJsonObject()) throw new IllegalArgumentException();
                bytes=pool.request(path,input.getAsJsonObject(),user).toString().getBytes(StandardCharsets.UTF_8);
            } else {
                e.sendResponseHeaders(404,-1);
                return;
            }
            e.sendResponseHeaders(200,bytes.length);
            e.getResponseBody().write(bytes);
        } catch(JsonParseException | IllegalArgumentException bad){
            e.sendResponseHeaders(400,-1);
        } catch(java.sql.SQLException err){
            err.printStackTrace();
            e.sendResponseHeaders(500,-1);
        } finally { e.close(); }
    }

    public static void main(String[] args) {
        SpringApplication.run(Main.class, args);
    }

    @Bean(destroyMethod = "close")
    @ConfigurationProperties("spring.datasource.druid")
    static DruidDataSource dataSource(DataSourceProperties properties) {
        DruidDataSource source = properties.initializeDataSourceBuilder()
                .type(DruidDataSource.class).build();
        source.addConnectionProperty("sslMode", "REQUIRED");
        return source;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        int port=Integer.parseInt(System.getenv().getOrDefault("MUSE_PORT","8766"));

        server=HttpServer.create(new InetSocketAddress("0.0.0.0",port),64);
        server.createContext("/",this::handle);
        executor=Executors.newFixedThreadPool(8);
        server.setExecutor(executor);
        server.start();
        String url="http://127.0.0.1:"+server.getAddress().getPort()+"/";
        System.out.println(url);

        if(args.containsOption("open") && java.awt.Desktop.isDesktopSupported()){
            try { java.awt.Desktop.getDesktop().browse(URI.create(url)); }
            catch(Exception ex){ System.out.println("Open "+url); }
        }
    }

    @PreDestroy
    void stop() {
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdown();
        }
    }
}
