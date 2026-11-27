# mmcv / mmseg 最小 shim

官方 TopFormer 依赖 `mmcv-full==1.3.14` + `mmsegmentation`，这在 Python 3.12 +
现代 clang 上编不出来（2021 年的 C++ 扩展）。

但 TopFormer 骨干实际只用到三样东西：`ConvModule`、`build_norm_layer`、`BaseModule`，
而且 `ConvModule` 全部是 1×1 卷积——语义可以完全等价复现。

**关键约束**：子模块命名必须与 mmcv 一致（`conv` / `bn` / `activate`），
否则权重键对不上。当前实现加载官方 checkpoint 是**零缺失、零多余**；
如果改了命名，`eval_topformer_boundary.py` 会直接报错退出，不会静默跑错。

用法：

```bash
.venv-sem/bin/python tools/eval_topformer_boundary.py --dir <图片目录> \
    --ckpt /tmp/tf_b.pth --shim tools/topformer_shim --out <输出目录>
```
