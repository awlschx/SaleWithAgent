from pydantic import BaseModel


class chat_response(BaseModel):
    content: str #ai回复的内容
    status: str = "SENT"