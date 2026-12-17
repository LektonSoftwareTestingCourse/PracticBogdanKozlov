import argparse
import json
import time
from pathlib import Path
from urllib.request import Request, urlopen

TERMINAL = 'http://127.0.0.1:8085/api/simulator/terminal'
CARDS = 'http://127.0.0.1:8081/api/cards'


def call(url, data=None):
    if data is not None:
        req = Request(url, method='POST', data=json.dumps(data).encode(), headers={'Content-Type': 'application/json'})
    else:
        req = url
    with urlopen(req, timeout=30) as response:
        return response.status, response.read()


def main():
    parser = argparse.ArgumentParser(description='Run the 5 TPS smoke on a fresh Practice 8 stack.')
    parser.add_argument('output', type=Path, help='Directory for run timestamps')
    output = parser.parse_args().output
    output.mkdir(parents=True, exist_ok=True)
    if json.loads(call(CARDS + '?status=ACTIVE&limit=1')[1])['total'] != 0:
        raise SystemExit('Expected an empty Practice 8 card database.')
    for _ in range(50):
        status, _ = call(CARDS, {'bin': '400000', 'cardholderName': 'SMOKE TEST', 'currencyCode': '643',
                                'dailyLimit': 400_000_000, 'monthlyLimit': 400_000_000,
                                'initialBalance': 400_000_000})
        assert status == 201
    assert json.loads(call(CARDS + '?status=ACTIVE&limit=1')[1])['total'] == 50
    print('50 cards prepared', flush=True)
    tps, warmup_seconds, measurement_seconds = 5, 75, 315
    assert call(TERMINAL + '/start-continuous', {'tps': tps, 'transactionType': 'NORMAL'})[0] == 200
    started_at = time.time()
    print(f'Warmup started at {started_at}', flush=True)
    try:
        time.sleep(warmup_seconds)
        measurement_from = time.time()
        print(f'Measurement started at {measurement_from}', flush=True)
        time.sleep(measurement_seconds)
        measurement_to = time.time()
    finally:
        stopped = call(TERMINAL + '/stop', {})[0]
    assert stopped == 200
    timing = dict(tps=tps, cards=50, warmup_started_at=started_at, measurement_from=measurement_from,
                  measurement_to=measurement_to, stopped_at=time.time())
    (output / 'timing.json').write_text(json.dumps(timing, indent=2) + '\n')
    print(timing, flush=True)


if __name__ == '__main__':
    main()
