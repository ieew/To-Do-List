"""Web 面板静态页面与旧地址跳转。"""

from __future__ import annotations

from httpx import AsyncClient


async def test_panel_index_served(client: AsyncClient) -> None:
    r = await client.get("/panel/")
    assert r.status_code == 200
    assert r.headers["content-type"].startswith("text/html")
    assert "/panel/static/core.js" in r.text
    assert "/panel/static/tokens.css" in r.text


async def test_panel_index_without_trailing_slash(client: AsyncClient) -> None:
    assert (await client.get("/panel")).status_code == 200


async def test_panel_static_assets(client: AsyncClient) -> None:
    tokens = await client.get("/panel/static/tokens.css")
    assert tokens.status_code == 200
    assert "--color-bg" in tokens.text
    css = await client.get("/panel/static/app.css")
    assert css.status_code == 200
    assert ".task-check" in css.text
    js = await client.get("/panel/static/core.js")
    assert js.status_code == 200
    assert "export" in js.text


async def test_legacy_dsh_redirects_to_panel(client: AsyncClient) -> None:
    r = await client.get("/dsh/", follow_redirects=False)
    assert r.status_code == 302
    assert r.headers["location"] == "/panel/"


async def test_panel_static_traversal_blocked(client: AsyncClient) -> None:
    r = await client.get("/panel/static/%2e%2e/page.py")
    assert r.status_code == 404
