import argparse
import json
import math
import re
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path
from statistics import median
from urllib.parse import urlencode
from urllib.request import urlopen


def get(url, **params):
    with urlopen(f'{url}?{urlencode(params)}', timeout=20) as response:
        return json.load(response)


def client_entries(file):
    return [json.loads(line) for line in file.read_text().splitlines() if line.startswith('{')]


def nearest_rank(values, percentile):
    return sorted(values)[math.ceil(len(values) * percentile) - 1]


def main():
    parser = argparse.ArgumentParser(description='Compare client, Prometheus and Logger metrics.')
    parser.add_argument('evidence', type=Path, help='Directory containing timing.json, observer.jsonl and logger.log')
    evidence = parser.parse_args().evidence
    timing = json.loads((evidence / 'timing.json').read_text())
    begin, end = timing['measurement_from'], timing['measurement_to']
    start = timing['warmup_started_at']
    records = client_entries(evidence / 'observer.jsonl')
    measure = [row for row in records if begin <= row['sent_at'] < end]
    warmup = [row for row in records if start <= row['sent_at'] < begin]
    terminals = {row['terminal'] for row in measure}
    if len(terminals) != 1:
        raise SystemExit('Expected requests from one continuous terminal in the measurement window.')
    terminal = terminals.pop()
    lookup = {(row['terminal'], row['stan']): row for row in measure}
    ready = Counter((row['http'], row['code']) for row in measure)
    amounts = defaultdict(int)
    hits = Counter()
    for row in records:
        amounts[row['pan']] += row['amount']
        hits[row['pan']] += 1
    latencies = [row['latency_ms'] for row in measure]
    print('timing', timing)
    print('warmup', len(warmup), 'measurement', len(measure), 'codes', ready, 'duration', end - begin)
    print('terminal', terminal, 'first/last', measure[0]['stan'], measure[-1]['stan'], 'unique', len(lookup),
          'unique w+measure', len({row['stan'] for row in warmup + measure}))
    print('client p50/p95/p99/max', *(nearest_rank(latencies, p) for p in (0.50, 0.95, 0.99)), max(latencies),
          'RPS', len(measure) / (end - begin), 'max_per_card', max(amounts.values()), max(hits.values()), len(hits))
    print('60s windows', [sum(begin + w <= row['sent_at'] < begin + w + 60 for row in measure) for w in range(0, 300, 60)])

    gateway = 'http://127.0.0.1:8080/api/transactions/search'
    offset = 0
    logger = []
    while True:
        payload = get(gateway, offset=offset, limit=500)
        rows = payload['transactions']
        logger.extend(rows)
        offset += len(rows)
        if offset >= payload['total'] or not rows:
            break
    found = Counter((row['terminalId'], row['stan']) for row in logger if (row['terminalId'], row['stan']) in lookup)
    print('API found', len(found), 'API entries', len(logger), 'duplicates', [n for n in found.values() if n > 1],
          'statuses', Counter(row['status'] for row in logger if (row['terminalId'], row['stan']) in lookup))

    received = {}
    for stamp, stan in re.findall(r'^(\S+).*Received TX (\d{6}) from queue', (evidence / 'logger.log').read_text(), re.M):
        if (key := (terminal, stan)) in lookup:
            received[key] = datetime.fromisoformat(stamp).timestamp()
    lag = [(stamp - lookup[key]['sent_at']) * 1000 for key, stamp in received.items()]
    print('logger received', len(received))
    if lag:
        print('send-to-consumer median/p95/max', round(median(lag), 3), round(nearest_rank(lag, .95), 3),
              round(max(lag), 3), 'last delivery relative to stop request',
              round((max(received.values()) - end) * 1000, 3))

    prometheus = 'http://127.0.0.1:9090/api/v1/'
    wall = round(end - begin)
    queries = {
        'gateway total estimate': f'sum(increase(http_server_requests_seconds_count{{application="gateway",uri="UNKNOWN",method="POST"}}[{wall}s]))',
        'gateway p95 seconds': f'histogram_quantile(0.95,sum by (le)(increase(http_server_requests_seconds_bucket{{application="gateway",uri="UNKNOWN",method="POST"}}[{wall}s])))',
        'gateway RPS during measurement': 'sum(rate(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN",method="POST"}[1m]))',
        'RabbitMQ Ready': 'sum by(queue)(rabbitmq_queue_messages_ready)',
        'RabbitMQ Unacked': 'sum by(queue)(rabbitmq_queue_messages_unacked)',
        'CPU usage': 'max by(application)(process_cpu_usage)',
        'Hikari active': 'max by(application)(hikaricp_connections_active)',
        'Hikari max': 'max by(application)(hikaricp_connections_max)',
        'Hikari pending': 'max by(application)(hikaricp_connections_pending)',
    }
    for key, query in queries.items():
        if key in ['gateway total estimate', 'gateway p95 seconds']:
            series = get(prometheus + 'query', query=query, time=end)['data']['result']
            print(key, series)
        else:
            series = get(prometheus + 'query_range', query=query, start=begin, end=end, step=15)['data']['result']
            print(key, [(s['metric'], len(samples), min(samples), max(samples), samples[-1])
                        for s in series if (samples := [float(v) for _, v in s['values']])])
    for label, when in [('stop + 15s', end + 15), ('stop + 30s', end + 30)]:
        series = get(prometheus + 'query', query='sum(rabbitmq_queue_messages_ready + rabbitmq_queue_messages_unacked)',
                     time=when)['data']['result']
        print(label, series)


if __name__ == '__main__':
    main()
