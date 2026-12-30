# Concentus 1.2 上游 fork 说明（无本地补丁）

`libs/concentus-1.2.jar` 是 **Concentus 1.2 发布物原样副本**，Explainstone **不再做本地修改**，
也不在 jar 内写补丁标记。原 P1（CVE-2017-0381，`NLSF.silk_NLSF_stabilize` 饱和回退）已由
Concentus 1.2（libopus 1.3.1 基线）自带，并有库侧 `NlsfStabilizeTest` 与本仓库 `NLSFPatchTest` 守住。

## 来源

- 发布仓库：`Concentus-for-Explainstone-Release`（Gitee 公开仓），tag `v1.2`，commit `a52cd0a`
- 源码工作副本：`C:\Users\CGZN_Tablet\Source_code\concentus-lostromb-float`（`build\Concentus.jar` 与发布物同哈希）
- 上游起点：`github.com/lostromb/concentus` master `9edc8dc`；libopus 基线 **1.3.1**（`v1.3.1`，`e85ed77`）
- 包名：`org.concentus`（旧包名 `io.github.jaredmdobson.concentus` 不再使用）
- 许可：BSD-3-Clause；许可正文随主 jar 根分发（`LICENSE-concentus.txt`）
- 库侧现行台账：`C:\Users\CGZN_Tablet\Source_code\concentus-lostromb-float\PLAN.md` §1–§2（决策表 D1–D20）

## jar 校验值

- 文件：`libs/concentus-1.2.jar`
- 字节数：383,847
- SHA-256：`7af5ae39cefcdcfe3f0be635b37dd2240b0cb2c07285902cfc3956fec1b1eb81`
- MD5：`17173097f0ff5236f750458179b0c56a`
- MANIFEST：`Implementation-Title: Concentus`、`Implementation-Version: 1.2`
- 内容：Java 8 字节码；jar 内仅 `META-INF/MANIFEST.MF` 与 `org/concentus/**`（无 LICENSE 文件、无本地补丁标记、无 maven 元数据）

## 本地修改

**无**。项目侧只做 import 切换与接入（批次 A 只换依赖与包名）；若以后发现库缺陷，按决策 DD 的照查照修流程在库仓修复并重新发布版本，不直接改本 jar。
