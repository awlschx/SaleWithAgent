# app/logging.py
import logging
import sys

from app.trace_context import TraceIdLogFilter

_FORMAT = "%(asctime)s %(levelname)s [traceId:%(trace_id)s] %(name)s | %(message)s"

logging.basicConfig(
    level=logging.INFO,
    format=_FORMAT,
    stream=sys.stdout,
)
# 确保所有 root handler（含被其他库提前创建的）都能注入 trace_id，避免格式化 KeyError
for _handler in logging.getLogger().handlers:
    if not any(isinstance(f, TraceIdLogFilter) for f in _handler.filters):
        _handler.addFilter(TraceIdLogFilter())
log = logging.getLogger("agent")
