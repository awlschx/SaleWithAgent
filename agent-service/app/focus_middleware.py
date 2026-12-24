import os

from langchain.agents.middleware import AgentMiddleware
from langchain_core.messages import SystemMessage

from app.logging import log
from app.prompts.blocks import render_focus_block


class FocusStateMiddleware(AgentMiddleware):
    """把会话焦点注入 system 层；没有焦点就原样透传。"""

    def wrap_model_call(self, request, handler):
        return handler(self._inject(request))

    async def awrap_model_call(self, request, handler):
        return await handler(self._inject(request))

    def _inject(self, request):
        ctx = getattr(request.runtime, "context", None) or {}
        focus = ctx.get("focus") if isinstance(ctx, dict) else getattr(ctx, "focus", None)

        # 排查开关：FOCUS_INJECT=0 时完全不注入，用来确认"焦点块是不是让模型不肯调工具"
        inject_off = os.environ.get("FOCUS_INJECT", "1") == "0"

        # 诊断：这里能看到模型这次拿到几个工具。tools=0 说明工具没绑上，跟提示词无关。
        log.info("model_call tools=%d focus=%s inject_off=%s",
                 len(request.tools or []), bool(focus), inject_off)

        if inject_off or not focus:
            return request                      # 没有焦点，不动 system，保住前缀缓存

        try:
            block = render_focus_block(focus)
        except Exception as e:                  # 渲染失败不能让整轮对话挂掉
            log.error("render_focus_block failed: %s", e)
            return request

        if not block:
            return request

        base = request.system_message.content if request.system_message else ""
        if not isinstance(base, str):           # 某些模型的 system content 是 block 列表
            base = str(base)
        return request.override(
            system_message=SystemMessage(content=f"{base}\n\n{block}" if base else block)
        )
