# SuperSonic

## 本地开发调试

本地开发需要分别启动后端（Java）和前端（React）。

### 后端

要求：Java 21 + Maven。

先整体构建再启动脚本：

```bash
./assembly/bin/supersonic-build.sh standalone
./assembly/bin/supersonic-daemon.sh start
```

输出：assembly/log/error.log

```log
错误: 找不到或无法加载主类 com.tencent.supersonic.StandaloneLauncher
原因: java.lang.ClassNotFoundException: com.tencent.supersonic.StandaloneLauncher
```

`ClassNotFoundException` 的原因是：`supersonic-daemon.sh` 是从 `assembly/lib/*.jar` 加载类路径的，而 `baseDir` 被解析为脚本所在目录的上一级（即 `assembly/`）。源码仓库里 `assembly/lib/` 并不存在 —— jar 包只存在于构建产物中。

也就是说，**不能直接在源码目录里运行 `supersonic-daemon.sh`**。

正确流程：

```bash
# 1. 构建（会执行 mvn package + 前端打包，产物在 assembly/build/ 下）
./assembly/bin/supersonic-build.sh standalone

# 2. 解压生成的 release zip
cd assembly/build
unzip supersonic-standalone-<version>.zip
cd supersonic-standalone-<version>

# 3. 在解压后的目录里启动（该目录下有 bin/ lib/ conf/）
./bin/supersonic-daemon.sh start
```

`supersonic-build.sh` 会把 `launchers/standalone/target/*.tar.gz` 和前端包打进 `assembly/build/supersonic-standalone-<version>.zip`，解压后的目录才包含 `lib/` 下的所有 jar 和 `conf/` 配置。

如果你只是想做本地开发调试，更简单的方式是跳过 daemon 脚本，在 IDE 中直接运行 `launchers/standalone` 模块的启动类 `com.tencent.supersonic.StandaloneLauncher`（这是合并 Chat + Headless 的默认模式）。

1. 先 `mvn install -DskipTests` 编译依赖模块
2. 配置环境变量
   > 2026-10-14 的提交 9ca13f8791f5895a9f24ebb3afa4dd0bcd19f089 添加了强制要求，提交说明是 fix(auth): require a deployment-specific JWT signing secret。这个提交移除了 appSecret 的公开默认值，并在 AuthenticationConfig.java 增加启动校验。目的是避免部署继续使用公开的 JWT 签名密钥——否则知道默认值的人可能伪造令牌。见 README_CN.md。

    配置方式是：

    ```bash
    <!-- 一次性 -->
    export SUPERSONIC_JWT_SECRET="$(openssl rand -hex 64)"
    <!-- 存于环境变量 -->
    echo "export SUPERSONIC_JWT_SECRET=\"$(openssl rand -hex 64)\"" >> ~/.zshenv
    ```

    随后启动应用；配置文件会将它映射为 supersonic:${SUPERSONIC_JWT_SECRET}。Docker Compose 也要求设置该环境变量。

    如果配置缺失，@Value("${s2.authentication.token.appSecret}") 没有默认值，会在注入配置时失败；如果配置了但格式错误、密钥过短或仍是公开默认值，则会被 @PostConstruct 校验拒绝。校验要求 appKey:secret 映射，密钥至少 64 字节，并拒绝公开默认值。

3. 在 IDE 里运行 `launchers/standalone/src/main/java/com/tencent/supersonic/StandaloneLauncher.java`
4. 默认端口 **9080**，数据库通过环境变量 `S2_DB_TYPE` 控制，默认使用内置的 `h2`，无需额外配置即可启动。

   可以加 JVM 参数指定数据库：java -Dspring.profiles.active=h2

5. 如需 MySQL/PostgreSQL，设置 `S2_DB_TYPE=mysql` 或 `S2_DB_TYPE=postgresql`（对应 `application-mysql.yaml` / `application-postgresql.yaml`）。

启动后访问 <http://localhost:9080> 。

#### 测试

部分模块（如 launchers-chat 等）打包时它需要把 reactor 内的模块依赖（如 common:jar）以jar 文件形式打进 texgz。但当前这次 Maven 构建对上游模块 common 没有执行 jar 打包（源码里 mvn test / 断点续跑 -rf ：launchers-chat 这类构建只跑到 test 或未产出/注册 jar），Maven 就把该 inter-module 依赖解析到了编译输出目录 common/target/classes —— 这是一个目录，而 assembly 要求是文件，于是报 "isn't a file"。

按仓库文档的完整构建命令，先走完整的 clean package(或 install)，把各依赖模块的 jar 都产出来，再单独跑测试：

```powershell
# 完整构建(生成所有模块 jar)
mvn clean install -DskipTests "-Dspotless.skip=true"

# 之后单独跑测试，不会触发 launchers-chat 的汇编打包
mvn test "-Dspotless.skip=true"

# 限定模块与单元测试，不会触发汇编打包
mvn test -pl headless/chat -am "-Dtest=SchemaCorrectorTest" "-Dspotless.skip=true"

# 限定模块测试
mvn test -pl launchers/standalone "-Dspotless.skip=true"
```

> bash环境不用加""号。

### 前端

要求：Node.js >= 16，pnpm 9.12.3+。

```bash
cd webapp
./start-fe-dev.sh
```

```powershell
cd webapp
./start-fe-dev.bat
```

前端 dev server 运行后访问 <http://localhost:9000>，接口代理到后端 9080。

注意：`webapp/package.json` 只是 workspace 根配置，实际前端代码在 `webapp/packages/supersonic-fe/`。
