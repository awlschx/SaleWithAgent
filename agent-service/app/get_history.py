import os
from asyncio import timeout
from dataclasses import dataclass

import httpx
from dotenv import load_dotenv


@dataclass(frozen=True)
class History:
    messages: list[tuple[str,str]]
    state: str
    detail:str=""

    @property
    def degraded(self):
        return self.state in {"timeout", "upstream", "contract"}


load_dotenv()
JAVA_BASE_URL = os.environ["JAVA_BASE_URL"]
INTERNAL_TOKEN = os.environ["INTERNAL_TOKEN"]
async def fetch_history(client, conversation_id, current_message_id, user_id) -> History:
    try:
        r = await client.get(
        url=JAVA_BASE_URL+f"/internal/conversations/{conversation_id}/context",
        params={"beforeMessageId":current_message_id},
        headers={"X-Internal-Token": INTERNAL_TOKEN,
                 "X-User-Id": str(user_id), },
        timeout=3.0,
    )
    except httpx.TimeoutException as e:
        return History([], "timeout", str(e))
    except httpx.HTTPError as e:
        return History([], "upstream", str(e))
    if r.status_code in (401, 403):
        return History([], "upstream", f"auth {r.status_code}")
    if r.status_code != 200:
        return History([], "upstream", f"HTTP {r.status_code}")
    try:
        items = r.json()["data"]["items"] or []
    except (KeyError, TypeError):
        return History([], "contract", r.text[:200])
    return History([(m["role"], m["content"]) for m in items], "ok" if items else "empty")