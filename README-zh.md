# mcloader-injector

[English](README.md) | 简体中文

本项目提供一个Java Agent，将 Minecraft 的各种 modloader 的 installer 的 HTTP(S) 下载地址按参数中的前缀转发表改写。

目前支持

- [x] Forge
- [x] Neoforge
- [x] Fabric

## 使用

### 单源前缀转发

一个 `-Dmcloader.injector.rule.xxx` 参数指定一条规则，后缀名称可以任意指定：

```sh
java \
  '-Dmcloader.injector.rule.forge=https://maven.minecraftforge.net/=>https://bmclapi2.bangbang93.com/maven/' \
  '-Dmcloader.injector.rule.fabric=https://maven.fabricmc.net/=>https://bmclapi2.bangbang93.com/maven/' \
  -javaagent:/path/mcloader-injector-agent.jar \
  -jar installer.jar --installServer
```

安装器命令和选项仍使用各自原有用法，示例中的 `--installServer` 不是 Fabric 的选项。

也可以一次传整个表：

```sh
TABLE='https://origin.example/a/=>https://mirror.example/b/|https://other.example/=>https://mirror.example/other/'
java "-Dmcloader.injector.table=$TABLE" -javaagent:/path/mcloader-injector-agent.jar -jar installer.jar
# 或 agent 参数
java "-javaagent:/path/mcloader-injector-agent.jar=$TABLE" -jar installer.jar
```

- 会优先合并 `mcloader.injector.table`、`mcloader.injector.rule` 和 `mcloader.injector.rule.*`；没有这些属性时才使用 agent 参数。
- 对于 Table，每个值用 `from=>to` 表示规则，多个规则用 `|` 分隔；整个参数加引号。

### 多源按序 Fallback 下载

通过 `mcloader.injector.sources` 按优先级声明源列表，并用 `mcloader.injector.source.<id>` 定义每个源（映射表或 `original` 直连原地址）：

```sh
java \
  -Dmcloader.injector.sources=bmclapi,official \
  '-Dmcloader.injector.source.bmclapi=https://maven.minecraftforge.net/=>https://bmclapi2.bangbang93.com/maven/|https://libraries.minecraft.net/=>https://bmclapi2.bangbang93.com/libraries/' \
  -Dmcloader.injector.source.official=original \
  -javaagent:/path/mcloader-injector-agent.jar \
  -jar installer.jar --installServer
```

- 每个文件的 `GET` / `HEAD` 请求按 `sources` 顺序依次尝试匹配的候选地址（自动去重）；单候选请求直接走 JDK 原生连接。
- 多候选请求在连接异常、超时、重定向目标失败、HTTP `4xx`/`5xx` 或响应体中途截断时，自动回退到下一个候选源。
- `sources` / `source.<id>` 不能与单源参数 `table` / `rule*` 混用；每个声明的 `<id>` 必须有且仅有对应的 `mcloader.injector.source.<id>`。

可选回退运行参数（多候选请求生效）：

| 属性 | 默认值 | 说明 |
| --- | --- | --- |
| `mcloader.injector.connectTimeout` | `10000` | 调用方未设置连接超时时使用的默认毫秒数（`0` 表示不覆盖） |
| `mcloader.injector.readTimeout` | `30000` | 调用方未设置读取超时时使用的默认毫秒数（`0` 表示不覆盖） |
| `mcloader.injector.tempDir` | 系统临时目录 | 响应体超过 `1 MiB` 时溢出缓冲临时文件的目录 |

## 构建

构建需要 JDK 17 或更新版本；生成的 agent 和 bridge 使用 Java 8 字节码/API。

```sh
./gradlew build
```

产物：`agent/build/libs/mcloader-injector-agent.jar`。bridge 和隔离后的 ASM 已包含其中，不需额外 classpath。

## 日志

日志只写 stderr，未引入额外日志库：

```sh
java -Dmcloader.injector.log=debug \
  '-Dmcloader.injector.rule.forge=https://maven.minecraftforge.net/=>https://bmclapi2.bangbang93.com/maven/' \
  -javaagent:/path/mcloader-injector-agent.jar -jar installer.jar --installServer
```

| 值 | 内容 |
| --- | --- |
| `error`（默认） | 初始化和字节码转换失败 |
| `info` | 加上初始化摘要和成功切换到后备源的回退记录 |
| `debug` | 再加上已改写的类/调用点数、实际 URL 改写与候选尝试细节 |

- URL 日志只显示协议、host、port 和 path，隐藏 userinfo、query、fragment；路径本身不做隐私识别。
- 不记录未匹配请求或恒等规则；关闭 debug 时不拼接调试消息。

### 可订阅结构化事件

默认关闭（`none`）；指定 `-Dmcloader.injector.events=stderr` 时（与 `mcloader.injector.log` 级别独立），会在每次实际发起下载尝试或切换到后备源时向 stderr 输出带固定前缀 `[mcloader-injector:event] ` 的单行 JSON（URL 同样脱敏）：

```text
[mcloader-injector:event] {"type":"download","source":"bmclapi","url":"https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1/forge.jar","target":"https://bmclapi2.bangbang93.com/maven/net/minecraftforge/forge/1.20.1/forge.jar"}
[mcloader-injector:event] {"type":"fallback","from":"bmclapi","to":"official","url":"https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1/forge.jar","target":"https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1/forge.jar","reason":"HTTP 404"}
```

- `download`：首次尝试某个源（单源旧参数模式 `source` 为 `"default"`，未匹配任何规则直连透传时为 `"direct"`）。
- `fallback`：前一个候选源因建连/状态码/流截断失败，切换到下一个候选源尝试。

## 原理

替换应用字节码里的 `URL.openConnection()`、`URL.openConnection(Proxy)` 和 `URL.openStream()` 调用。保留原 Proxy 参数、标准连接类型与异常。
