# Concentus（`libs/concentus-1.0.2-explainstone1.jar`）——已本地修改

这个第三方 jar **不是上游原样产物**：我们在其中打了一个安全补丁（P1），并在 jar 内写入
`META-INF/explainstone/concentus-patch.txt` 作为机器可查的标记。

## 原件与来源

- Maven 坐标：`io.github.jaredmdobson:concentus:1.0.2`（纯 Java Opus 解码器，BSD-3-Clause）。
- 原 jar 文件（仓库历史中曾以 `libs/concentus-1.0.2.jar` 提交）：
  - SHA-256 `3584da8a1ac7e0814a03ce3c1b1e70250bf7b07668bc39eea1048796d6471ce3`
  - MD5 `acbe932e26d09c43a721ac8816819652`
  - SHA-1 `3658ef53df76c1fb635617c03320cd56dfdd49f3`（与 Maven Central 的 `.sha1` 一致）
- 该构件是从 `github.com/jaredmdobson/concentus` 发布的 fork；该源码仓库现已 404。
  上游 Java 移植在 `github.com/lostromb/concentus`（master `9edc8dc`）。

## 本地修改清单

| 补丁 | 日期 | 改动 | 依据 |
|---|---|---|---|
| **P1** | 2026-12-18 | `io/github/jaredmdobson/concentus/NLSF.class`：`silk_NLSF_stabilize()` 的回退循环把 `NLSF_Q15[i-1] + NDeltaMin_Q15[i]` 改为 `Inlines.silk_ADD_SAT16(NLSF_Q15[i-1], NDeltaMin_Q15[i])` | **CVE-2017-0381**；libopus 修复提交 `79e8f527b0344b0897a65be35e77f7885bd99409`（v1.2 起） |

改动的类用 JDK 8 `javac -g` 重新编译自上游 `lostromb/concentus` 的 `NLSF.java`
（包名改为 `io.github.jaredmdobson.concentus`）。编译前先与 jar 里的原 class 做过归一化
字节码对比：除这一处饱和加法外完全一致。jar 内其余全部 class 与资源都未改动。

## 修改后的 jar

- 文件：`libs/concentus-1.0.2-explainstone1.jar`，426,785 字节
- SHA-256：`83ef077da5fc3c07efd4230920fa83910c46a9c6434073b71341795985a7f6fb`
- MD5：`05b95c203e731380e97c5998c78bfbc1`
- 内含新增标记：`META-INF/explainstone/concentus-patch.txt`

## 配套代码加固（非库内修改）

- `audio/openal/OpusPcmSource.java`：解码时把 Concentus `Inlines.OpusAssert` 抛出的
  `AssertionError`（`Error`，不是 `RuntimeException`）转成 `IllegalStateException`，
  让播放、曲目分析（只 catch `Exception`）等全部按“文件损坏”路径处理。
- `audio/openal/ChunkProducer.java`：解码线程对 `RuntimeException | AssertionError` 兜底，
  畸形曲目只结束当前曲目，不让 `Error` 逃出线程变成未捕获异常。
