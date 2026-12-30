# 依赖与许可证台账

本文件是 Explainstone 唯一一份第三方依赖台账：版本、来源、许可、是否随包分发、本地修改。
**改动 `libs/` 或 `build.gradle` 的依赖后必须同步本文件**——`src/test/java/com/ginka/explainstone/arch/DependencyLedgerTest.java`
校验 `libs/` 下每个 `.jar` 的文件名、字节数、SHA-256 在台账里都有一条，且台账提到的 `libs/*.jar` 必须真实存在。

## 1. 随包分发（摊进主 jar）

| 组件 | 文件 | 字节数 | SHA-256 | 来源 | 许可 | 本地修改 | 打包 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Concentus 1.2 | `libs/concentus-1.2.jar` | 383847 | `7af5ae39cefcdcfe3f0be635b37dd2240b0cb2c07285902cfc3956fec1b1eb81` | `Concentus-for-Explainstone-Release` 发布仓 tag `v1.2`（commit `a52cd0a`；源码仓 `concentus-lostromb-float`，基于 `lostromb/concentus` master `9edc8dc`，基线 libopus 1.3.1） | BSD-3-Clause | **无**（原样发布 jar；CVE-2017-0381 的 NLSF 饱和回退修复由 v1.2 自带，见 `libs/CONCENTUS-PATCHES.md`） | `build.gradle` 的 `embed` → 摊进主 jar（排除 `META-INF/MANIFEST.MF` 与 `META-INF/maven/**`） |
| JOrbis 0.0.17（上游原样） | `libs/jorbis-0.0.17.jar` | 99701 | `e067f29a3701426b67ed973036949c6e58ca5bb53eef7240b2e71e286d252a9e` | 上游发布物 `org.jcraft:jorbis:0.0.17`（Maven Central 唯一版本；pom 声明 LGPL；jar 含 46 个类：`com.jcraft.jogg` 5 个 + `com.jcraft.jorbis` 41 个） | LGPL-2.1 | **无**（原样留档，仅来源校验） | 不进主 jar（不 embed） |
| JOrbis 0.0.17（包名重定位派生） | `libs/jorbis-0.0.17-relocated.jar` | 103140 | `ee2cce8443f19f68e8a6b22679d7ffd14eeae4c82a0b8956a7852607ef2b7123` | 由上游 jar 经离线 ASM 生成（`tools/RelocateJorbis.java`，说明见 `libs/JORBIS-RELOCATED.md`） | LGPL-2.1 | **仅包名重定位**：`com/jcraft/jogg/**` → `com/ginka/explainstone/audio/jcraft/jogg/**`、`com/jcraft/jorbis/**` → `com/ginka/explainstone/audio/jcraft/jorbis/**`，不改逻辑；保留 MANIFEST、去掉 `META-INF/maven/**` | `build.gradle` 的 `embed` → 摊进主 jar（排除 `META-INF/MANIFEST.MF` 与 `META-INF/maven/**`） |

- 主 jar 根目录带 `LICENSE-concentus.txt`（来源 `src/main/resources/LICENSE-concentus.txt`）：Concentus 1.2 的 BSD-3 许可正文与版本说明；`mcmod.info` 的 `credits` 指向它。
- 主 jar 根目录带 `LICENSE-jorbis.txt`（来源 `src/main/resources/LICENSE-jorbis.txt`）：JOrbis 0.0.17 的 LGPL-2.1 许可正文、上游 / 派生文件哈希与仅包名重定位的修改声明；`mcmod.info` 的 `credits` 指向它。
- MD5 校验值：`concentus-1.2.jar` 为 `17173097f0ff5236f750458179b0c56a`；`jorbis-0.0.17.jar` 为 `4794379b6074b962bb4cab21bfdb8d9c`；`jorbis-0.0.17-relocated.jar` 为 `d91865f09816edb6793ad5715bb71052`。
- 为什么 JOrbis 必须重定位：Minecraft 1.12.2 原版分发的 `com.paulscode:codecjorbis:20101023` 也提供 `com.jcraft.*`，Forge 1.12.2 的 `LaunchClassLoader` 按 URL 顺序会先命中原版那份；直接摊入同包名的 0.0.17 不会生效。派生 jar 仅改包名，本项目只引用重定位后的包 `com.ginka.explainstone.audio.jcraft.*`，原版 codecjorbis 留给原版自身使用。

## 2. 仅测试期（不进主 jar）

| 组件 | 文件 | 字节数 | SHA-256 | 来源 | 许可 | 本地修改 | 用途 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| JUnit | `libs/junit-4.13.2.jar` | 384581 | `8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3` | Maven Central `junit:junit:4.13.2` | EPL-1.0（jar 内 `LICENSE-junit.txt`） | 无 | `build.gradle` 的 `testImplementation files(...)` |
| Hamcrest Core | `libs/hamcrest-core-1.3.jar` | 45024 | `66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9` | Maven Central `org.hamcrest:hamcrest-core:1.3` | BSD-3-Clause（jar 根 `LICENSE.txt`） | 无 | `build.gradle` 的 `testImplementation files(...)` |

两个 jar 都不摊进主 jar。MD5 校验值：`junit-4.13.2.jar` 为 `d98a9a02a99a9acd22d7653cbcc1f31f`，`hamcrest-core-1.3.jar` 为 `6393363b47ddcbba82321110c3e07519`。

## 3. 随原版分发、我们不持有副本

这些依赖由 Minecraft 1.12.2 / Forge 在运行期提供（版本取自 Minecraft 1.12.2 的 `version.json` 库清单），本仓库没有它们的副本，也不把它们打进主 jar。

| 组件 | 坐标与版本 | 提供什么 | 许可 | 使用处 | 备注 |
| --- | --- | --- | --- | --- | --- |
| CodecJOrbis（含 jcraft jogg / jorbis） | `com.paulscode:codecjorbis:20101023` | `com.jcraft.jogg`、`com.jcraft.jorbis`（仅原版自身使用） | LGPL（jcraft 的 JOrbis / jogg） | 无（本项目音频解码改用第 1 节重定位后的 JOrbis 0.0.17） | 2010 年构件，代码早于上游 `org.jcraft:jorbis:0.0.17`；不持有副本、未修改；漏洞检查见附录 G.10.1 的 U59 行 |
| Gson | `com.google.code.gson:gson:2.8.0` | JSON 读写（`Gson` / `GsonBuilder`） | Apache-2.0 | `server/CatalogIndex`、`DeletedIndex`、`HistoryIndex`、`ServerSettings` | 不持有副本 |
| Log4j API | `org.apache.logging.log4j:log4j-api:2.8.1` | 日志接口（`LogManager` / `Logger`） | Apache-2.0 | `util/Log` | 不持有副本；实现由原版提供 |
| LWJGL 2 | `org.lwjgl.lwjgl:lwjgl:2.9.4-nightly-20150209` | `org.lwjgl.BufferUtils`、`org.lwjgl.openal.AL10` / `AL11` | BSD-3-Clause | `audio/openal/OpenAlTrack` | 不持有副本；OpenAL 本地库由原版提供 |

## 4. 构建期工具（不随包分发）

| 工具 | 版本 / 位置 | 许可 | 用途 |
| --- | --- | --- | --- |
| JDK | Zulu JDK 8（`D:\zulu_jdk_8`） | GPLv2 with Classpath Exception | 编译；产物必须是 JDK 8 字节码 |
| Gradle | 5.6.4（`C:\Users\CGZN_Tablet\ForgeLibs\gradle-5.6.4` 或仓库 `gradlew`） | Apache-2.0 | 构建 |
| ForgeGradle | `3.+` | LGPL-2.1（Forge 项目） | Forge 构建插件 |
| Minecraft Forge | `net.minecraftforge:forge:1.12.2-14.23.5.2864` | LGPL-2.1（Forge；仓库根 `LICENSE.txt`） | 运行期依赖 / 构建基准 |
| MCP mappings | `snapshot_20171003-1.12` | MCP 许可（仓库根 `LICENSE.txt`：MCP 数据许可不可传递） | 映射 |

> 上游 fork 说明与校验值：`libs/CONCENTUS-PATCHES.md`。
