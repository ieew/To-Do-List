"""§4.2：同一设备的多个 nudge 在合并窗口内只发一个。"""

from __future__ import annotations

from app.features.dsh.broker import NudgeCoalescer


def test_same_device_collapses_to_one() -> None:
    c = NudgeCoalescer()
    for seq in range(1, 51):
        c.add("dsh/user/dsh-ime-1", seq, n=seq)
    items = c.drain()
    assert len(items) == 1, "50 条通知应该只产生 1 个 nudge"
    topic, seq, n = items[0]
    assert topic == "dsh/user/dsh-ime-1"
    assert seq == 50, "合并后必须保留最大的 seq，否则设备会漏拉中间的消息"
    assert n == 50
    assert c.coalesced == 49


def test_different_devices_are_not_merged() -> None:
    c = NudgeCoalescer()
    c.add("a", 1, 1)
    c.add("b", 2, 2)
    c.add("a", 3, 3)
    items = sorted(c.drain())
    assert items == [("a", 3, 3), ("b", 2, 2)]
    assert c.coalesced == 1


def test_drain_clears_slots() -> None:
    c = NudgeCoalescer()
    c.add("a", 1, 1)
    assert len(c.drain()) == 1
    assert c.empty
    assert c.drain() == []
