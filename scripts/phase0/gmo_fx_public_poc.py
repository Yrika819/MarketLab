#!/usr/bin/env python3
"""One-shot, read-only schema probe for GMO Coin FX Public API.

Never prints or persists quote values. No API credentials or private endpoints.
"""

import json
import re
import sys
from urllib.error import URLError
from urllib.request import Request, urlopen

URL = "https://forex-api.coin.z.com/public/v1/ticker"
SYMBOL = "USD_JPY"
DECIMAL = re.compile(r"^-?\d+(?:\.\d+)?$")


def main() -> int:
    request = Request(URL, headers={"User-Agent": "MarketLab-Phase0-readonly-poc/1.0"})
    try:
        with urlopen(request, timeout=15) as response:
            status_code = response.status
            payload = json.load(response)
    except (URLError, TimeoutError, ValueError) as exc:
        print(f"request=failed reason={type(exc).__name__}")
        return 1

    if status_code != 200 or payload.get("status") != 0:
        print(f"request=failed http_status={status_code} api_status={payload.get('status')}")
        return 1

    rows = payload.get("data")
    if not isinstance(rows, list):
        print("schema=failed data_is_list=false")
        return 1

    matches = [row for row in rows if isinstance(row, dict) and row.get("symbol") == SYMBOL]
    if len(matches) != 1:
        print(f"schema=failed ticker_rows={len(rows)} target_matches={len(matches)}")
        return 1

    row = matches[0]
    bid, ask = row.get("bid"), row.get("ask")
    valid = (
        isinstance(bid, str)
        and isinstance(ask, str)
        and DECIMAL.fullmatch(bid) is not None
        and DECIMAL.fullmatch(ask) is not None
        and isinstance(row.get("timestamp"), str)
        and isinstance(row.get("status"), str)
    )
    if not valid:
        print("schema=failed quote_fields_valid=false")
        return 1

    print(
        "request=ok http_status=200 api_status=0 "
        f"ticker_rows={len(rows)} symbol={SYMBOL} "
        "bid_ask_decimal_strings=true timestamp_present=true "
        f"market_status={row['status']} quote_values=withheld"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
