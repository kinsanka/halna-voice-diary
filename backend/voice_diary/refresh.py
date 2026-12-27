"""One outstanding owner request, no durable jobs or device data."""
import asyncio
import secrets


class RefreshBroker:
    def __init__(self, pickup=3.0, completion=25.0):
        self.pickup = pickup
        self.completion = completion
        self.pending = asyncio.Event()
        self.active = None
        self.ticket = None
        self.claimed = asyncio.Event()
        self.result = None
        self.last_delivery = float("-inf")

    async def request(self):
        if self.active is None or self.active.done():
            self.active = asyncio.create_task(self._request())
        return await asyncio.shield(self.active)

    async def _request(self):
        loop = asyncio.get_running_loop()
        if loop.time() - self.last_delivery < 60:
            return "recent_request"
        self.ticket = secrets.token_hex(16)
        self.result = loop.create_future()
        self.claimed.clear()
        self.pending.set()
        try:
            try:
                await asyncio.wait_for(self.claimed.wait(), self.pickup)
            except TimeoutError:
                return "offline"
            try:
                return await asyncio.wait_for(self.result, self.completion)
            except TimeoutError:
                return "timeout"
        finally:
            self.pending.clear()
            self.ticket = None
            self.result = None

    async def listen(self, request, timeout=300):
        # Abandon disconnected HTTP waiters so they cannot consume a future request.
        async def disconnected():
            while (await request.receive())["type"] != "http.disconnect":
                pass

        ready = asyncio.create_task(self.pending.wait())
        closed = asyncio.create_task(disconnected())
        try:
            await asyncio.wait((ready, closed), timeout=timeout, return_when=asyncio.FIRST_COMPLETED)
            if closed.done() or not self.pending.is_set():
                return None
            self.pending.clear()
            self.claimed.set()
            self.last_delivery = asyncio.get_running_loop().time()
            return self.ticket
        finally:
            ready.cancel()
            closed.cancel()
            await asyncio.gather(ready, closed, return_exceptions=True)

    def finish(self, ticket, status):
        if not self.claimed.is_set() or not self.ticket or ticket != self.ticket:
            return False
        if self.result is None or self.result.done() or status not in ("uploaded", "partial", "unavailable", "recent_request"):
            return False
        self.result.set_result(status)
        return True
