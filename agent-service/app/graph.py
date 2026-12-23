from langchain.agents import create_agent

from app.focus_middleware import FocusStateMiddleware
from app.llm import llm
from app.prompts.system import SYSTEM_V5
from app.tools import get_review_summary, search_products, get_product_detail

tools = [search_products, get_review_summary, get_product_detail]
agent = create_agent(llm, tools, system_prompt=SYSTEM_V5, middleware=[FocusStateMiddleware()])