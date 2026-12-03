"""Web 面板静态页面与旧地址跳转。"""

from __future__ import annotations

import pytest
from httpx import AsyncClient


async def test_panel_index_served(client: AsyncClient) -> None:
    r = await client.get("/", follow_redirects=False)
    assert r.status_code == 200
    assert r.headers["content-type"].startswith("text/html")
    for asset in ("core.js", "app.css", "tokens.css"):
        assert f'"/static/{asset}"' in r.text


async def test_health_remains_available(client: AsyncClient) -> None:
    assert (await client.get("/v1/health")).status_code == 200


@pytest.mark.parametrize("prefix", ["/static", "/panel/static"])
async def test_panel_static_assets(client: AsyncClient, prefix: str) -> None:
    for asset, expected in (
        ("tokens.css", "--color-bg"),
        ("app.css", ".task-check"),
        ("core.js", "export"),
    ):
        r = await client.get(f"{prefix}/{asset}")
        assert r.status_code == 200
        assert expected in r.text


@pytest.mark.parametrize(
    "path", ["/panel", "/panel/", "/panel/index.html", "/dsh", "/dsh/", "/dsh/index.html"]
)
@pytest.mark.parametrize("query", ["", "?from=old%20bookmark&tag=a&tag=b"])
async def test_legacy_entry_redirects_to_root(client: AsyncClient, path: str, query: str) -> None:
    r = await client.get(path + query, follow_redirects=False)
    assert r.status_code == 302
    assert r.headers["location"] == "/" + query


@pytest.mark.parametrize("prefix", ["/static", "/panel/static"])
async def test_panel_static_traversal_blocked(client: AsyncClient, prefix: str) -> None:
    r = await client.get(f"{prefix}/%2e%2e/page.py")
    assert r.status_code == 404
