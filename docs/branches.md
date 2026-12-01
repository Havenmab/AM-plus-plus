# 分支拓扑（2026-12-01 更新）

## 常驻分支

| 分支 | 作用 | 现状 |
| --- | --- | --- |
| `main` | 与上游 `Zennmn/AM-plus-plus` 同步，**不直接提交功能** | `8bdf6636`（对应上游 1.7.1） |
| `integ/all-features` | 集成所有功能，**真机包从这里出** | `51d62a4a` |
| `feat/region-port` | 旧版本线（Apple Music 6.5.3 等），与集成分支保持独立 | 长期存在 |

## 未合并的分支

| 分支 | 内容 | 说明 |
| --- | --- | --- |
| `feat/lyric-line-transition` | 换行弹簧之后的 13 个提交：快歌重瞄修复、诊断写文件、rowSettle / finishDispatch、两次 revert | **按决定保持独立，不并入 integ**；需要时可单独检出验证 |
| `automix-lab` | 独立的 AutoMix 试听 App（Kotlin + ONNX） | **orphan 分支**，与本仓库无共同历史；有自己的 `.github/workflows/build.yml`，推送即出 APK |

## 构建

- `.github/workflows/build.yml` 由 **push 与 pull_request** 触发，也支持 `workflow_dispatch`；
- 本地跑不了 Gradle（1.8 GiB 内存），所有构建走 CI：`bin/ampp-ci.sh build | logs | watch`；
- 产物 `AM-plus-plus-debug`，出包后删除被取代的旧 APK。

## 验证闸门

```bash
python3 scripts/verify-architecture.py                # 模块依赖 / 语义 API / 设置边界
python3 scripts/verify-profile-data.py                # profile 数据完整性（12 个精确 profile / 880 个目标）
python3 scripts/verify-host-profile.py <apk> --version-name 7.0.3 --version-code 1626
python3 scripts/verify-glass-reference.py             # 玻璃参数参考
```

## 历史与备份

- 2026-10-08 之前的 23 条功能分支已并入 `integ/all-features` 并删除，SHA 清单在 `.prep/branch-inventory-20261008-2111.txt`；
- 2026-11 的合并节点各自打了 backup tag：`backup/integ-before-upstream-169`、`backup/integ-before-main-171`、`backup/integ-before-line-transition`；
- 恢复任意被删分支：

```bash
git fetch origin 'refs/tags/backup/*:refs/tags/backup/*'
git checkout -b restore/<name> backup/<name>
```
