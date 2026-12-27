import asyncio
import json
from concurrent.futures import ThreadPoolExecutor

from fastapi.testclient import TestClient

from voice_diary.api import create_app
from voice_diary.crypto import ALGORITHM, Encryption
from voice_diary.refresh import RefreshBroker


def test_refresh(settings):
    enc = Encryption(settings.key)
    url = "/api/v1/life/refresh"
    headers = {"Authorization": "Bearer " + settings.token, "X-VD-Accept-Enc": ALGORITHM,
               "X-VD-Body-Enc": ALGORITHM}

    def post(path, data):
        response = client.post(url + path, headers=headers, content=enc.seal(enc.wire, json.dumps(data).encode()))
        return json.loads(enc.open(enc.wire, response.content))

    with TestClient(create_app(settings)) as client, ThreadPoolExecutor() as pool:
        assert client.get(url + "/wait").status_code == 401
        assert client.post(url, headers=headers, content=b"bad").status_code == 400
        assert post("", {"action": "invalid"})["detail"] == "Only refresh is supported"
        owner = pool.submit(post, "", {"action": "refresh"})
        response = client.get(url + "/wait", headers=headers)
        ticket = json.loads(enc.open(enc.wire, response.content))["ticket"]
        assert ticket
        assert not post("/finish", {"ticket": "wrong", "status": "uploaded"})["accepted"]
        assert post("/finish", {"ticket": ticket, "status": "partial"})["accepted"]
        result = owner.result(2)
        assert result == {"status": "partial", "usage_uploaded_at": None,
                          "location_recorded_at": None, "health_uploaded_at": None}
        assert not post("/finish", {"ticket": ticket, "status": "uploaded"})["accepted"]
        assert post("", {"action": "refresh"})["status"] == "recent_request"


def test_expiry_and_coalescing():
    class Connected:
        async def receive(self):
            await asyncio.Future()

    async def scenario():
        broker = RefreshBroker(pickup=0.05, completion=0.05)
        assert await broker.request() == "offline"
        assert await broker.listen(Connected(), 0.01) is None
        callers = [asyncio.create_task(broker.request()) for _ in range(3)]
        ticket = await broker.listen(Connected(), 0.5)
        assert ticket and (await asyncio.gather(*callers)) == ["timeout"] * 3
        assert not broker.finish(ticket, "uploaded")
    asyncio.run(scenario())

def test_disconnected_listener_cannot_claim_later_request():
    class Closed:
        async def receive(self):
            return {"type": "http.disconnect"}

    async def scenario():
        broker = RefreshBroker(pickup=0.03)
        assert await broker.listen(Closed(), 0.1) is None
        assert await broker.request() == "offline"
    asyncio.run(scenario())
