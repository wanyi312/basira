"""Basira 模型引擎的外部工作节点（Python）。

工作节点订阅 ``me.work.<能力>`` 主题，收到作业步骤后在租约内执行，期间按消息中的 ``heartbeat_interval_s``
发送心跳续租，完成后把结果（或错误）回传模型引擎。执行令牌失效（租约过期后已重新投递、作业已取消）时，
心跳返回 ``continue = false``，工作节点应立即放弃该步骤；迟到的结果会被模型引擎丢弃。

用法见 README.md 和 example_translate.py。
"""

from .worker import StepError, Worker, WorkItem

__all__ = ["StepError", "Worker", "WorkItem"]
