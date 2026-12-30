# JOrbis 0.0.17 包名重定位说明

本仓库随主 jar 摊入的是 **重定位版** JOrbis 0.0.17（只改包名，不改逻辑），不是原版包名的 jar。

## 为什么必须重定位

Forge 1.12.2 的 `LaunchClassLoader` 是 URLClassLoader：初始 URL 来自启动 classpath（Minecraft
原版提供的 `com.paulscode:codecjorbis:20101023` 在前），mods 目录里的 jar 由
`ModClassLoader.addFile` 追加到 URL 列表末尾。`URLClassLoader` 按顺序找类，直接把同包名的
`com.jcraft.*` 0.0.17 摊进主 jar 会先命中旧版 codecjorbis，升级不会生效。

## 上游与派生文件

| 文件 | 字节数 | MD5 | SHA-256 | 说明 |
| --- | --- | --- | --- | --- |
| `jorbis-0.0.17.jar` | 99701 | `4794379b6074b962bb4cab21bfdb8d9c` | `e067f29a3701426b67ed973036949c6e58ca5bb53eef7240b2e71e286d252a9e` | 上游 `org.jcraft:jorbis:0.0.17` 发布物，原样留档，**不 embed** |
| `jorbis-0.0.17-relocated.jar` | 103140 | `d91865f09816edb6793ad5715bb71052` | `ee2cce8443f19f68e8a6b22679d7ffd14eeae4c82a0b8956a7852607ef2b7123` | 派生 jar，**embed** 进主 jar；46 个类 |

类清单：上游 46 个类（`com.jcraft.jogg` 5 个 + `com.jcraft.jorbis` 41 个）、`META-INF/MANIFEST.MF`；
派生 jar 保留 MANIFEST，去掉 `META-INF/maven/**`，类按下列规则映射，条目按名称排序生成。

## 映射

- `com/jcraft/jogg/**` → `com/ginka/explainstone/audio/jcraft/jogg/**`
- `com/jcraft/jorbis/**` → `com/ginka/explainstone/audio/jcraft/jorbis/**`

## 生成方式

生成器：`tools/RelocateJorbis.java`（用离线可用的 ASM，Gradle 缓存中的
`org.ow2.asm:asm-debug-all:5.2`）。先 `javac` 编译生成器，再执行：

```
java -cp <asm-debug-all-5.2.jar> RelocateJorbis libs/jorbis-0.0.17.jar libs/jorbis-0.0.17-relocated.jar
```

输出为确定性字节序（条目排序、时间戳置 0），修改代码后重新生成并同步
`libs/DEPENDENCY-LEDGER.md` 与 `DependencyLedgerTest` 的哈希。
