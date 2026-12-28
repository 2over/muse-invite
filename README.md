# Muse 接力 · Java 公益版

安装 JDK 17 和 Maven，用 IntelliJ IDEA 打开 pom.xml，等待 Maven 导入依赖。配置数据库后运行 muse.Main。服务监听所有 IPv4 网卡，默认端口为 8766。本机访问 http://127.0.0.1:8766/ ，外部访问时使用服务器的 IP 地址和端口。

## 数据与迁移

Spring Boot 从项目根目录的 mysql.local.properties 读取数据库连接信息。文件包含 muse.mysql.url、muse.mysql.username 和 muse.mysql.password 三项。src/main/resources/application.yml 中的 spring.datasource 引用这些属性，spring.datasource.druid 配置连接池。

修改本地连接信息后重启即可。修改 YAML 后，在 IDEA 中重新运行 Main，或用 Maven 重新打包。首次启动会在 muse_invite 建立 codes、claims 和 muse_queue 表。MUSE_PORT 可设置本地端口。

## 开发

- 用 IntelliJ IDEA 打开 pom.xml，运行 muse.Main，工作目录选项目根目录。
- 运行 mvn package，生成包含运行依赖的 Spring Boot 可执行文件 target/muse.jar。依赖缓存完整时可用 mvn -o package 离线打包。
- 在项目根目录运行 java -jar target/muse.jar。日志请写到 target 目录外，避免占用文件导致 clean 失败。
- src/main/java/muse/Main.java 处理 HTTP 和匿名 Cookie，Pool.java 管理 MySQL 和排队事务，src/main/resources/index.html 是前端。
- 依赖包括 Spring Boot JDBC、MySQL Connector/J、Druid、Gson、MyBatis-Plus 和 Web3j。

## 互助规则

三个队列分别排队。首次升级会为 codes 表增加 queue_id 列和队列索引，已有邀请码归入队列 1，保留原有顺序。升级时数据库账号需要 ALTER 权限。分享和领取时可选择队列，未指定时使用队列 1。

新码入队尾，领取后移到同一队列的队尾，保留 180 秒。每个浏览器只能同时保留一个码，每小时最多分享 5 次、领取 10 次，三个队列共用限额。跳过自己提交和 24 小时内领过的码。连续两次无效反馈暂停分发，成功反馈会清零失效计数。加入或最近成功后满 14 天无成功反馈即退出发放，原记录保留。

页面每 3 秒更新各队列总数和空闲数。总数包含保留中的码，空闲数排除它们。暂停和退出的码不参与统计及排名。

这是本地版本。兑换结果来自用户反馈。邀请码以明文存储，请保护数据库和备份。匿名 Cookie 只能提供基础限流，清除后可重置身份。公网部署前应另配 HTTPS、服务端限流和防刷措施。

