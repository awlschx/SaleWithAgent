
from pydantic import Field
from pydantic import BaseModel


class chat_request(BaseModel):


    message: str

    conversation_id: int = Field(alias="conversationId")

    currentMessage_id: int = Field(alias="currentMessageId")

    user_id: int = Field(alias="userId")
