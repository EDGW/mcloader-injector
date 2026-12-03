# mcloader-injector

English | [简体中文](README-zh.md)

This project provides a Java agent that rewrites HTTP(S) download URLs used by Minecraft modloader installers according to a prefix forwarding table supplied through parameters.

Currently supported:

- [x] Forge
- [x] NeoForge
- [x] Fabric

## Usage

### Single-Source Prefix Forwarding

Each `-Dmcloader.injector.rule.xxx` parameter specifies one rule. The suffix can be any name:

```sh
java \
  '-Dmcloader.injector.rule.forge=https://maven.minecraftforge.net/=>https://bmclapi2.bangbang93.com/maven/' \
  '-Dmcloader.injector.rule.fabric=https://maven.fabricmc.net/=>https://bmclapi2.bangbang93.com/maven/' \
  -javaagent:/path/mcloader-injector-agent.jar \
  -jar installer.jar --installServer
```

Use the installer's own commands and options. The `--installServer` option shown above is not a Fabric installer option.

Alternatively, supply the entire table:

```sh
TABLE='https://origin.example/a/=>https://mirror.example/b/|https://other.example/=>https://mirror.example/other/'
java "-Dmcloader.injector.table=$TABLE" -javaagent:/path/mcloader-injector-agent.jar -jar installer.jar
# Or use agent arguments
java "-javaagent:/path/mcloader-injector-agent.jar=$TABLE" -jar installer.jar
```

- The agent first merges `mcloader.injector.table`, `mcloader.injector.rule`, and `mcloader.injector.rule.*`. Agent arguments are used only when none of these properties are present.
- In a table, each rule is written as `from=>to`. Separate multiple rules with `|` and quote the entire argument.

### Multi-Source Ordered Fallback

Declare the ordered source chain with `mcloader.injector.sources` and define each source with `mcloader.injector.source.<id>` (either a `|`-separated mapping table or `original` for direct upstream access):

```sh
java \
  -Dmcloader.injector.sources=bmclapi,official \
  '-Dmcloader.injector.source.bmclapi=https://maven.minecraftforge.net/=>https://bmclapi2.bangbang93.com/maven/|https://libraries.minecraft.net/=>https://bmclapi2.bangbang93.com/libraries/' \
  -Dmcloader.injector.source.official=original \
  -javaagent:/path/mcloader-injector-agent.jar \
  -jar installer.jar --installServer
```

- For each `GET` / `HEAD` file request, matching candidate URLs are tried in `sources` order (deduplicated). Single-candidate requests use native JDK connections directly.
- Multi-candidate requests automatically fall back to the next source on connection errors, timeouts, failed redirect hops, HTTP `4xx`/`5xx` statuses, or mid-stream body truncation.
- `sources` / `source.<id>` cannot be mixed with `table` / `rule*`; every `<id>` in `sources` must match a corresponding `mcloader.injector.source.<id>` property.

Optional fallback runtime properties (applied to multi-candidate requests):

| Property | Default | Description |
| --- | --- | --- |
| `mcloader.injector.connectTimeout` | `10000` | Default connect timeout in ms when unset by the caller (`0` disables default) |
| `mcloader.injector.readTimeout` | `30000` | Default read timeout in ms when unset by the caller (`0` disables default) |
| `mcloader.injector.tempDir` | System temp dir | Directory for temporary spill files when buffered response bodies exceed `1 MiB` |

## Build

Building requires JDK 17 or newer. The generated agent and bridge target Java 8 bytecode and APIs.

```sh
./gradlew build
```

Output: `agent/build/libs/mcloader-injector-agent.jar`. The bridge and relocated ASM are bundled; no extra classpath is required.

## Logging

Logs are written exclusively to stderr. No additional logging library is used:

```sh
java -Dmcloader.injector.log=debug \
  '-Dmcloader.injector.rule.forge=https://maven.minecraftforge.net/=>https://bmclapi2.bangbang93.com/maven/' \
  -javaagent:/path/mcloader-injector-agent.jar -jar installer.jar --installServer
```

| Value | Output |
| --- | --- |
| `error` (default) | Initialization and bytecode transformation failures |
| `info` | Also reports initialization summary and successful source fallback recoveries |
| `debug` | Also reports rewritten classes/call-site counts, URL rewrites, and candidate attempt details |

- URL logs include only the scheme, host, port, and path. User information, query strings, and fragments are omitted. Paths themselves are not inspected for sensitive information.
- Unmatched requests and identity mappings are not logged. Debug messages are not constructed when debug logging is disabled.

### Subscribable Structured Events

Disabled by default (`none`). Setting `-Dmcloader.injector.events=stderr` (independent of `mcloader.injector.log`) emits single-line JSON events prefixed with `[mcloader-injector:event] ` to stderr whenever an HTTP(S) download attempt starts or falls back to the next source (with the same URL redaction):

```text
[mcloader-injector:event] {"type":"download","source":"bmclapi","url":"https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1/forge.jar","target":"https://bmclapi2.bangbang93.com/maven/net/minecraftforge/forge/1.20.1/forge.jar"}
[mcloader-injector:event] {"type":"fallback","from":"bmclapi","to":"official","url":"https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1/forge.jar","target":"https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1/forge.jar","reason":"HTTP 404"}
```

- `download`: emitted when attempting the first matched source (`"default"` in legacy single-table mode, `"direct"` for unmatched passthrough URLs).
- `fallback`: emitted immediately when switching from a failed source to the next candidate source.

## How it works

The agent replaces calls to `URL.openConnection()`, `URL.openConnection(Proxy)`, and `URL.openStream()` in application bytecode. Original proxy arguments, standard connection types, and exceptions are preserved.
