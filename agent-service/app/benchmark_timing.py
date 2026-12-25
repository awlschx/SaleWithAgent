"""Opt-in timing-only telemetry for local benchmarks (no prompts or tokens)."""
import json
import os
from pathlib import Path
from threading import Lock
from time import monotonic_ns

from langchain_core.callbacks import BaseCallbackHandler

from app.trace_context import get_trace_id

_file_lock = Lock()
_timing_file = Path(__file__).resolve().parents[1] / "data" / "perf" / "python-bench.log"


def enabled():
    return os.getenv("AGENT_BENCH_TIMING", "") == "1"


def emit(kind, *, trace=None, **fields):
    trace = trace or get_trace_id()
    if enabled() and trace.startswith("bench-"):
        line = "BENCH_TIMING " + json.dumps({"kind": kind, "trace": trace, **fields})
        print(line, flush=True)
        # Persist opt-in telemetry only, so IDE runs need not export a console.
        try:
            with _file_lock:
                _timing_file.parent.mkdir(parents=True, exist_ok=True)
                with _timing_file.open("a", encoding="utf-8") as out:
                    out.write(line + "\n")
        except OSError:
            print("BENCH_TIMING_FILE_ERROR (console timing is still available)", flush=True)


class ModelTiming(BaseCallbackHandler):
    """Record SDK chat-model call wall intervals, including streaming and retry wait."""
    run_inline = True

    def __init__(self):
        self.starts = {}
        self.lock = Lock()

    def on_chat_model_start(self, serialized, messages, *, run_id, **kwargs):
        trace = get_trace_id()
        if enabled() and trace.startswith("bench-"):
            with self.lock:
                self.starts[run_id] = (trace, monotonic_ns())

    def _finish(self, run_id, outcome):
        with self.lock:
            start = self.starts.pop(run_id, None)
        if start:
            trace, start_ns = start
            emit("model", trace=trace, start_ns=start_ns, end_ns=monotonic_ns(), outcome=outcome)

    def on_llm_end(self, response, *, run_id, **kwargs):
        self._finish(run_id, "ok")

    def on_llm_error(self, error, *, run_id, **kwargs):
        self._finish(run_id, "error")
