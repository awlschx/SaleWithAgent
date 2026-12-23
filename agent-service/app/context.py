# -*- coding: utf-8 -*-
"""请求级上下文变量：工具回调 Java 时取当前用户 id。"""

from contextvars import ContextVar

# 当前请求的用户 id：routes/chat.py 里 set，tools.py 里 get
user_id_var: ContextVar[int] = ContextVar("user_id")
