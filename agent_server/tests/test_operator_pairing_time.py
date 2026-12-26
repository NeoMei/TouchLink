from datetime import datetime, timedelta, timezone

from app.db.models import WeChatCsOperatorPairing
from app.services.wechat_operator_relay import serialize_operator_pairing


def test_operator_pairing_timestamps_are_unambiguous_after_sqlite_read():
    # SQLite returns naive UTC. Browsers otherwise interpret this as local time.
    naive = datetime(2026, 12, 25, 18, 2, 25)
    aware = datetime(2026, 12, 26, 2, 2, 25, tzinfo=timezone(timedelta(hours=8)))
    row = WeChatCsOperatorPairing(
        expires_at=naive, verified_at=aware, confirmed_at=None,
        created_at=naive, updated_at=aware,
        expected_operator_wechat_id="", observed_sender_wechat_id="",
    )
    payload = serialize_operator_pairing(row)
    for key in ("expires_at", "verified_at", "created_at", "updated_at"):
        assert payload[key] == "2026-12-25T18:02:25+00:00"
    assert payload["confirmed_at"] is None
