"""智能体头像与提示词优化 HTTP 路由（对齐 AgentAvatarController / AgentPromptController）。"""

import asyncio

from fastapi import Body, Request, Response

from service.agent_assets import open_agent_avatar, optimize_agent_prompt
from service.local_session import SessionError


def mount_agent_assets(router, engine, access, error, *, text_model=None):
    @router.get('/agents/{identifier}/avatar')
    def agent_avatar(identifier: str, request: Request, publishedVersion: int = 0):
        try:
            actor = access(request)
            raw, mime = open_agent_avatar(engine, actor, identifier, publishedVersion)
        except SessionError as exc:
            return error(request, exc, protected=True)
        return Response(
            content=raw,
            media_type=mime,
            headers={
                'Cache-Control': 'private, no-store',
                'X-Content-Type-Options': 'nosniff',
                'Content-Security-Policy': "sandbox; default-src 'none'",
            },
        )

    @router.post('/agents/optimize-prompt')
    async def agent_optimize_prompt(request: Request, body: dict = Body(...)):
        try:
            actor = await asyncio.to_thread(access, request)
            return await optimize_agent_prompt(engine, actor, body, text_model)
        except SessionError as exc:
            return error(request, exc, protected=True)
