from __future__ import annotations

import asyncio
import time
from abc import ABC, abstractmethod


class LeaseBackend(ABC):
    @abstractmethod
    async def acquire(self, device_id: str, owner_task_id: str, ttl_sec: int) -> bool: ...

    @abstractmethod
    async def renew(self, device_id: str, owner_task_id: str, ttl_sec: int) -> bool: ...

    @abstractmethod
    async def release(self, device_id: str, owner_task_id: str) -> None: ...

    @abstractmethod
    async def owner(self, device_id: str) -> str | None: ...

    async def close(self) -> None:
        return None


class InMemoryLeaseBackend(LeaseBackend):
    """Zero-dependency exclusive device Lease lock for local development & tests."""

    def __init__(self) -> None:
        self._leases: dict[str, tuple[str, float]] = {}
        self._lock = asyncio.Lock()

    def _prune(self, device_id: str) -> None:
        entry = self._leases.get(device_id)
        if entry is not None and entry[1] <= time.monotonic():
            self._leases.pop(device_id, None)

    async def acquire(self, device_id: str, owner_task_id: str, ttl_sec: int) -> bool:
        async with self._lock:
            self._prune(device_id)
            if device_id in self._leases:
                return False
            self._leases[device_id] = (owner_task_id, time.monotonic() + ttl_sec)
            return True

    async def renew(self, device_id: str, owner_task_id: str, ttl_sec: int) -> bool:
        async with self._lock:
            self._prune(device_id)
            entry = self._leases.get(device_id)
            if entry is None or entry[0] != owner_task_id:
                return False
            self._leases[device_id] = (owner_task_id, time.monotonic() + ttl_sec)
            return True

    async def release(self, device_id: str, owner_task_id: str) -> None:
        async with self._lock:
            entry = self._leases.get(device_id)
            if entry is not None and entry[0] == owner_task_id:
                self._leases.pop(device_id, None)

    async def owner(self, device_id: str) -> str | None:
        async with self._lock:
            self._prune(device_id)
            entry = self._leases.get(device_id)
            return entry[0] if entry else None


class RedisLeaseBackend(LeaseBackend):
    """Production distributed exclusive device Lease backed by Redis NX EX."""

    def __init__(self, redis_url: str) -> None:
        import redis.asyncio as redis  # type: ignore

        self._redis = redis.from_url(redis_url, decode_responses=True)

    @staticmethod
    def _key(device_id: str) -> str:
        return f"agent:device:lease:{device_id}"

    async def acquire(self, device_id: str, owner_task_id: str, ttl_sec: int) -> bool:
        ok = await self._redis.set(self._key(device_id), owner_task_id, nx=True, ex=ttl_sec)
        return bool(ok)

    async def renew(self, device_id: str, owner_task_id: str, ttl_sec: int) -> bool:
        script = """
        if redis.call("GET", KEYS[1]) == ARGV[1] then
            return redis.call("EXPIRE", KEYS[1], tonumber(ARGV[2]))
        else
            return 0
        end
        """
        res = await self._redis.eval(script, 1, self._key(device_id), owner_task_id, str(ttl_sec))
        return bool(res)

    async def release(self, device_id: str, owner_task_id: str) -> None:
        script = """
        if redis.call("GET", KEYS[1]) == ARGV[1] then
            return redis.call("DEL", KEYS[1])
        else
            return 0
        end
        """
        await self._redis.eval(script, 1, self._key(device_id), owner_task_id)

    async def owner(self, device_id: str) -> str | None:
        return await self._redis.get(self._key(device_id))

    async def close(self) -> None:
        await self._redis.aclose()


def create_lease_backend(redis_url: str) -> LeaseBackend:
    if redis_url.strip():
        return RedisLeaseBackend(redis_url.strip())
    return InMemoryLeaseBackend()
