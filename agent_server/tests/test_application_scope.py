import httpx
import pytest

from app.config import Settings
from app.services.unihub_client import UniHubClient, UniHubError


@pytest.mark.asyncio
@pytest.mark.parametrize("returned", ["another-app", None, "touchlink"])
async def test_device_requires_matching_app_and_user(monkeypatch, returned):
    async def get(client, url, *, headers, params):
        assert url == "https://unihub.test/api/device/session"
        assert params == {"appId": "touchlink"}
        return httpx.Response(200, json={"appId": returned, "user": {"id": "user"}})

    monkeypatch.setattr(httpx.AsyncClient, "get", get)
    client = UniHubClient(origin="https://unihub.test", app_id="touchlink")
    if returned == "touchlink":
        await client.require_device_owner("test", "user")
    else:
        with pytest.raises(UniHubError, match="TouchLink"):
            await client.get_device_session("test")
    with pytest.raises(UniHubError):
        await client.require_device_owner("test", "different")


def test_refuse_shared_production_id():
    config = Settings(app_env="prod", unihub_origin="https://unihub.quukk.com/", unihub_app_id="other")
    with pytest.raises(RuntimeError, match="UNIHUB_APP_ID"):
        config.validate_runtime_config()
