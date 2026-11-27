"""mmcv.runner 的最小替代：BaseModule 就是 nn.Module，_load_checkpoint 就是 torch.load。"""
import torch
import torch.nn as nn

BaseModule = nn.Module


def _load_checkpoint(path, logger=None, map_location='cpu', **kwargs):
    return torch.load(path, map_location=map_location, weights_only=False)
