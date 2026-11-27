"""注册表的最小替代：register_module 只返回类本身，不做任何登记。"""


class Registry:
    def __init__(self, name=''):
        self.name = name

    def register_module(self, *args, **kwargs):
        def deco(cls):
            return cls
        return deco

    def get(self, name):
        raise NotImplementedError


BACKBONES = Registry('backbone')
HEADS = Registry('head')
SEGMENTORS = Registry('segmentor')
