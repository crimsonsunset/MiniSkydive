"""Transcription over an OpenAI-compatible `/v1/realtime` WebSocket (speech to text only, no model replies)."""
from __future__ import annotations

import asyncio
import base64
import json
import time
from typing import Any
from urllib.parse import urlparse

from ..config import ASRConfig
from .asr import ASREvent, clean_asr_transcript

_RATE = 24000
_CHUNK_BYTES = 48000
_MAX_WAIT_S = 6.0
_HOST_MODEL = "gpt-realtime-2.1"


def is_realtime_asr_endpoint(endpoint: str) -> bool:
    """Return True when the ASR endpoint is a realtime WebSocket rather than an HTTP upload URL."""
    return urlparse(endpoint).path.rstrip("/").endswith("/realtime")


class RealtimeASR:
    """Transcribes finished utterances over one reused socket, reconnecting when it drops."""

    def __init__(self, cfg: ASRConfig):
        self.cfg = cfg
        self.name = f"realtime:{cfg.model}"
        self._ws: Any = None
        self._key: tuple[Any, ...] | None = None
        self._lock = asyncio.Lock()

    def _desired_key(self) -> tuple[Any, ...]:
        """Return the settings that require a new socket when they change."""
        return (self.cfg.endpoint, self.cfg.model, self.cfg.language, tuple(self.cfg.keywords), self.cfg.api_key())

    def _transcription(self) -> dict[str, Any]:
        """Build the transcription settings; only the newer models take `languages` and `keywords`."""
        out: dict[str, Any] = {"model": self.cfg.model}
        if self.cfg.model in ("gpt-transcribe", "gpt-live-transcribe"):
            if self.cfg.language:
                out["languages"] = [self.cfg.language]
            if self.cfg.keywords:
                out["keywords"] = list(self.cfg.keywords)
        elif self.cfg.language:
            out["language"] = self.cfg.language
        return out

    async def _connect(self) -> Any:
        """Return the open socket, creating it if it is missing or the settings changed."""
        import websockets

        key = self._desired_key()
        if self._ws is not None and self._key == key:
            return self._ws
        await self._drop()
        url = self.cfg.endpoint.replace("https://", "wss://", 1).replace("http://", "ws://", 1)
        if "model=" not in url:
            url += f"{'&' if '?' in url else '?'}model={_HOST_MODEL}"
        token = self.cfg.api_key()
        headers = {"Authorization": f"Bearer {token}"} if token else None
        self._ws = await websockets.connect(url, additional_headers=headers, open_timeout=5.0, max_size=2**24)
        self._key = key
        audio_in = {
            "format": {"type": "audio/pcm", "rate": _RATE},
            "transcription": self._transcription(),
            "turn_detection": None,
        }
        session = {"type": "realtime", "output_modalities": ["text"], "audio": {"input": audio_in}}
        await self._ws.send(json.dumps({"type": "session.update", "session": session}))
        return self._ws

    async def _drop(self) -> None:
        """Close the socket so a late reply can never be read as the next utterance."""
        ws, self._ws = self._ws, None
        if ws is not None:
            ws.transport.abort()

    async def _exchange(self, pcm: bytes) -> str:
        """Send one utterance and wait for its transcript."""
        ws = await self._connect()
        for i in range(0, len(pcm), _CHUNK_BYTES):
            audio = base64.b64encode(pcm[i : i + _CHUNK_BYTES]).decode()
            await ws.send(json.dumps({"type": "input_audio_buffer.append", "audio": audio}))
        await ws.send(json.dumps({"type": "input_audio_buffer.commit"}))
        async for raw in ws:
            ev = json.loads(raw)
            etype = str(ev.get("type") or "")
            if etype == "error" or etype.endswith("input_audio_transcription.failed"):
                raise RuntimeError(f"Realtime ASR: {str((ev.get('error') or {}).get('message'))[:200]}")
            if etype.endswith("input_audio_transcription.completed"):
                await ws.send(json.dumps({"type": "conversation.item.delete", "item_id": ev.get("item_id")}))
                return clean_asr_transcript(str(ev.get("transcript") or ""))
        raise ConnectionError("Realtime ASR socket closed before the transcript arrived")

    async def prewarm(self) -> None:
        """Open the socket ahead of time so the first final transcript skips the handshake."""
        async with self._lock:
            await self._connect()

    async def transcribe(self, pcm: bytes, rate: int) -> ASREvent:
        """Transcribe one utterance, retrying once on a fresh socket if the reused one was dead."""
        from websockets.exceptions import ConnectionClosed

        from ..api.skydive_session import resample_pcm16

        t0 = time.perf_counter()
        pcm24k = resample_pcm16(pcm, rate, _RATE)
        async with self._lock:
            try:
                async with asyncio.timeout(min(self.cfg.timeout_s, _MAX_WAIT_S)):
                    try:
                        text = await self._exchange(pcm24k)
                    except (ConnectionClosed, ConnectionError):
                        await self._drop()
                        text = await self._exchange(pcm24k)
            except BaseException:
                await self._drop()
                raise
        return ASREvent(text=text, is_final=True, elapsed_ms=(time.perf_counter() - t0) * 1000.0)

    async def aclose(self) -> None:
        """Close the socket."""
        await self._drop()
