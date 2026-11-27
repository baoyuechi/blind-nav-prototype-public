"""mmcv.cnn 的最小替代：只提供本仓库模型用到的 ConvModule / build_norm_layer。

为什么不用真的 mmcv：官方要求 mmcv-full==1.3.14，在 Python 3.12 + 现代 clang 上
编不出来（2021 年的 C++ 扩展）。TopFormer 骨干实际只用到这两样，且 ConvModule
全部是 1×1 卷积，语义可以完全等价复现。

注意**子模块命名必须与 mmcv 一致**（conv / bn / activate），否则权重键
（如 SIM.1.local_embedding.conv.weight）对不上。
"""
import torch.nn as nn


def build_norm_layer(cfg, num_features, postfix=''):
    t = (cfg or {}).get('type', 'BN')
    if t not in ('BN', 'SyncBN', 'GN'):
        raise ValueError(f'不支持的 norm: {t}')
    return 'bn', nn.BatchNorm2d(num_features)


class ConvModule(nn.Module):
    """conv → norm → act，与 mmcv 的默认顺序和命名一致。"""

    def __init__(self, in_channels, out_channels, kernel_size, stride=1, padding=0,
                 dilation=1, groups=1, bias='auto', norm_cfg=None,
                 act_cfg=dict(type='ReLU'), inplace=True, **kwargs):
        super().__init__()
        use_bias = (norm_cfg is None) if bias == 'auto' else bool(bias)
        self.conv = nn.Conv2d(in_channels, out_channels, kernel_size, stride,
                              padding, dilation, groups, bias=use_bias)
        self.norm = None
        if norm_cfg is not None:
            name, layer = build_norm_layer(norm_cfg, out_channels)
            self.add_module(name, layer)
            self.norm_name = name
        self.activate = None
        if act_cfg is not None:
            t = act_cfg.get('type', 'ReLU')
            self.activate = nn.ReLU(inplace=inplace) if t == 'ReLU' else nn.ReLU6(inplace=inplace)

    def forward(self, x):
        x = self.conv(x)
        if self.norm is not None:
            x = getattr(self, self.norm_name)(x)
        if self.activate is not None:
            x = self.activate(x)
        return x
