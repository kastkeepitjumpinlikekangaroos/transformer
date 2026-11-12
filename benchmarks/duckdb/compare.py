#!/usr/bin/env python3
"""transformer query against the DuckDB CLI, on the same files and the same SQL.

Each engine runs as a fresh process per query, as a user at the command line
runs it: wall time from launch to exit and peak RSS (from /usr/bin/time -l on
macOS, -v on Linux). Runs alternate between the engines, and every result is
checked against DuckDB's: rows sorted, numbers to 6 significant digits.

The queries read the polymarket dataset (the Kaggle checkout README.md's
polymarket example uses) and files `prepare` derives from it with DuckDB:

  compare.py prepare                  # once: CSV exports, a parquet, a 3-day dir
  compare.py run [--runs 3] [--suite ob,small,sn,csv] [--only q1,q2]
                 [--tf name=jar ...]  # one or more transformer jars
  compare.py profile <query> [--tf name=jar]   # JFR: the hottest frames

docs/benchmarking.md ("Against DuckDB") says what each suite measures and how
the numbers were taken.
"""
import argparse, collections, csv, io, json, os, platform, re, statistics, subprocess, sys, time

ARCHIVE = os.path.expanduser(os.environ.get('POLYMARKET_ARCHIVE', '~/Downloads/archive'))
DATA = os.environ.get('TRANSFORMER_BENCH_DATA', os.path.join(os.environ.get('TMPDIR', '/tmp'), 'transformer-duckdb-bench'))
OUT = os.path.join(DATA, 'out')
JAVA = os.environ.get('JAVA', 'java')
REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DEFAULT_JAR = os.path.join(REPO, 'bazel-bin', 'transformer_deploy.jar')

TABLES = {
    'ob': f'{ARCHIVE}/orderbook/orderbook_2026-03-06.parquet',   # 326M rows, 2.1 GB
    'ob3': f'{DATA}/ob3',                                        # three orderbook days
    'mk': f'{ARCHIVE}/labels/market_targets.parquet',            # 124K markets
    'tr': f'{ARCHIVE}/labels/trades.parquet',                    # 4.1M trades
    'ft2': f'{DATA}/ft2.parquet',                                # 5.6M feature rows, minute as BIGINT
    'sn': f'{ARCHIVE}/snapshots/*.parquet',                      # 21 files, 51M rows of JSON text
    'trcsv': f'{DATA}/trades.csv',                               # 727 MB
    'ftcsv': f'{DATA}/features.csv',                             # 983 MB
}

# DuckDB's CSV sniffer reads `outcome`'s Yes/No as BOOLEAN; transformer reads text.
DUCK_CSV_OPTS = {'trcsv': ", types={'outcome': 'VARCHAR'}"}

SUMMARY = """SELECT market_id, COUNT(*) AS tick_count, AVG(spread) AS avg_spread,
  MAX(spread) AS max_spread, MIN(spread) AS min_spread, AVG(mid_price) AS avg_mid,
  MAX(mid_price) AS max_mid, MIN(mid_price) AS min_mid, AVG(change_size) AS avg_size,
  SUM(change_size) AS total_size, COUNT_IF(change_side = 'BUY') AS buys,
  COUNT_IF(change_side = 'SELL') AS sells,
  AVG(timestamp_created_at - timestamp_received) AS avg_latency,
  MAX(timestamp_created_at - timestamp_received) AS max_latency,
  MIN(timestamp_received) AS first_seen, MAX(timestamp_received) AS last_seen
FROM ob
WHERE best_bid >= 0 AND best_bid <= 1 AND best_ask >= 0 AND best_ask <= 1
  AND change_size >= 0
GROUP BY market_id
HAVING COUNT(*) > 100
ORDER BY tick_count DESC, market_id
LIMIT 10"""

# (name, suite, sql). `{out}` is a scratch directory for COPY.
QUERIES = [
    ('ob_count', 'ob', 'SELECT COUNT(*) AS n FROM ob'),
    ('ob_sum_float', 'ob', 'SELECT SUM(change_size) AS s, MIN(best_bid) AS mn, MAX(best_ask) AS mx FROM ob'),
    ('ob_avg_bigint', 'ob', 'SELECT AVG(timestamp_created_at - timestamp_received) AS l FROM ob'),
    ('ob_filter_num', 'ob', 'SELECT COUNT(*) AS n FROM ob WHERE change_price > 0.5 AND change_size < 100'),
    ('ob_filter_str', 'ob', "SELECT COUNT(*) AS n FROM ob WHERE change_side = 'BUY'"),
    ('ob_like', 'ob', "SELECT COUNT(*) AS n FROM ob WHERE market_id LIKE '0xab%'"),
    ('ob_case_sum', 'ob', "SELECT SUM(CASE WHEN change_side = 'BUY' THEN change_size * change_price ELSE 0 - change_size * change_price END) AS net FROM ob"),
    ('ob_gb_side', 'ob', 'SELECT change_side, COUNT(*) AS n, AVG(change_size) AS a FROM ob GROUP BY change_side ORDER BY change_side'),
    ('ob_gb_hour', 'ob', 'SELECT timestamp_received - timestamp_received % 3600000 AS hr, COUNT(*) AS n, AVG(mid_price) AS m FROM ob GROUP BY timestamp_received - timestamp_received % 3600000 ORDER BY hr'),
    ('ob_gb_market', 'ob', 'SELECT market_id, COUNT(*) AS n, AVG(spread) AS s, MAX(best_ask) AS m FROM ob GROUP BY market_id ORDER BY n DESC, market_id LIMIT 10'),
    ('ob_summary', 'ob', SUMMARY),
    ('ob_count_distinct', 'ob', 'SELECT COUNT(DISTINCT token_id) AS n FROM ob'),
    ('ob_topn', 'ob', 'SELECT market_id, change_size, timestamp_received FROM ob ORDER BY change_size DESC, timestamp_received, market_id LIMIT 10'),
    ('ob_join_mk', 'ob', 'SELECT m.category, COUNT(*) AS n, AVG(o.spread) AS s FROM ob o JOIN mk m ON o.market_id = m.condition_id GROUP BY m.category'),
    ('ob_copy_filter', 'ob', "COPY (SELECT * FROM ob WHERE market_id LIKE '0x1%') TO '{out}/ob_copy.parquet' (FORMAT parquet)"),
    ('tr_gb', 'small', 'SELECT condition_id, COUNT(*) AS n, SUM(size * price) AS notional FROM tr GROUP BY condition_id ORDER BY n DESC, condition_id LIMIT 10'),
    ('tr_window', 'small', 'WITH r AS (SELECT condition_id, price, ROW_NUMBER() OVER (PARTITION BY condition_id ORDER BY timestamp DESC, asset, side, price, size) AS rn FROM tr) SELECT COUNT(*) AS n, SUM(price) AS p FROM r WHERE rn = 1'),
    ('tr_sort_copy', 'small', "COPY (SELECT * FROM tr ORDER BY timestamp, asset, side, price, size) TO '{out}/tr_sorted.parquet' (FORMAT parquet)"),
    ('tr_print_csv', 'small', 'SELECT * FROM tr'),
    ('tr_join_mk', 'small', 'SELECT m.closed, COUNT(*) AS n, SUM(t.size) AS s FROM tr t JOIN mk m ON t.condition_id = m.condition_id GROUP BY m.closed ORDER BY m.closed'),
    ('ft_self_join', 'small', 'SELECT COUNT(*) AS n, AVG(b.close_mid - a.close_mid) AS d FROM ft2 a JOIN ft2 b ON a.market_id = b.market_id AND b.minute_ms = a.minute_ms + 60000'),
    ('sn_gb', 'sn', 'SELECT update_type, COUNT(*) AS n, SUM(LENGTH(data)) AS chars FROM sn GROUP BY update_type ORDER BY update_type'),
    ('trcsv_gb', 'csv', 'SELECT side, outcome, COUNT(*) AS n, SUM(size) AS s, AVG(price) AS p FROM trcsv GROUP BY side, outcome ORDER BY side, outcome'),
    ('ftcsv_agg', 'csv', 'SELECT COUNT(*) AS n, AVG(close_mid) AS m, SUM(total_volume) AS v, MAX(bid_depth) AS b FROM ftcsv'),
    ('ob3_gb_market', 'big', 'SELECT market_id, COUNT(*) AS n, AVG(spread) AS s FROM ob3 GROUP BY market_id ORDER BY n DESC, market_id LIMIT 10'),
]

# Rows not compared: a large result printed whole.
NO_CHECK = {'tr_print_csv'}


def tables_in(sql):
    return [t for t in TABLES if re.search(r'\b' + t + r'\b', sql)]


def duck_source(name):
    p = TABLES[name]
    if p.endswith('.csv'):
        return f"read_csv('{p}'{DUCK_CSV_OPTS.get(name, '')})"
    if os.path.isdir(p):
        return f"read_parquet('{p}/*.parquet')"
    return f"read_parquet('{p}')"


def duck_cmd(sql):
    views = ''.join(f'CREATE VIEW {t} AS SELECT * FROM {duck_source(t)}; ' for t in tables_in(sql))
    return ['duckdb', '-no-agent', '-csv', '-c', views + sql.format(out=OUT)]


def tf_cmd(jar, sql, jvm):
    args = [JAVA] + jvm + ['-jar', jar, 'query', '--format', 'csv']
    for t in tables_in(sql):
        args += ['--table', f'{t}={TABLES[t]}']
    return args + [sql.format(out=OUT)]


def timed(cmd, stdout_path):
    """Run `cmd`: (wall seconds, peak RSS bytes, exit code, stderr's last lines)."""
    mac = platform.system() == 'Darwin'
    wrapper = ['/usr/bin/time', '-l'] if mac else ['/usr/bin/time', '-v']
    with open(stdout_path, 'wb') as out:
        t0 = time.perf_counter()
        p = subprocess.run(wrapper + cmd, stdout=out, stderr=subprocess.PIPE)
        wall = time.perf_counter() - t0
    err = p.stderr.decode('utf-8', 'replace')
    if mac:
        m = re.search(r'(\d+)\s+maximum resident set size', err)
        rss = int(m.group(1)) if m else -1
    else:
        m = re.search(r'Maximum resident set size \(kbytes\): (\d+)', err)
        rss = int(m.group(1)) * 1024 if m else -1
    return wall, rss, p.returncode, err.strip()[-400:]


def rows_of(path):
    try:
        text = open(path, encoding='utf-8', errors='replace').read()
    except OSError:
        return None
    rows = list(csv.reader(io.StringIO(text)))[1:]

    def cell(v):
        try:
            return ('n', float(f'{float(v):.6g}'))
        except ValueError:
            return ('s', v.lower() if v.lower() in ('true', 'false') else v)
    return sorted(tuple(cell(v) for v in r) for r in rows)


def same(a, b):
    if a is None or b is None or len(a) != len(b):
        return False
    for ra, rb in zip(a, b):
        if len(ra) != len(rb):
            return False
        for (ka, va), (kb, vb) in zip(ra, rb):
            if ka == 'n' and kb == 'n':
                if va != vb and abs(va - vb) > 1e-6 * max(abs(va), abs(vb), 1e-12):
                    return False
            elif va != vb:
                return False
    return True


def run(a):
    os.makedirs(OUT, exist_ok=True)
    jars = [x.split('=', 1) for x in a.tf] or [['tf', DEFAULT_JAR]]
    jvm = a.jvm.split()
    only = set(filter(None, a.only.split(',')))
    skip = set(filter(None, a.skip.split(',')))
    suites = set(a.suite.split(','))
    qs = [q for q in QUERIES if (q[0] in only if only else q[1] in suites) and q[0] not in skip]
    engines = ([] if a.no_duck else [('duck', None)]) + [(n, j) for n, j in jars]
    width = 22 if a.runs > 1 else 16
    print(f"{'query':18} " + ' '.join(f'{e[0]:>{width}}' for e in engines) + ('   ratio' if not a.no_duck else '') +
          '  check')
    results = {}
    for name, suite, sql in qs:
        walls = {e[0]: [] for e in engines}
        rss = {e[0]: [] for e in engines}
        outs, errs = {}, {}
        for _ in range(a.runs):
            for ename, jar in engines:
                cmd = duck_cmd(sql) if ename == 'duck' else tf_cmd(jar, sql, jvm)
                op = os.path.join(OUT, f'{name}.{ename}.out')
                w, r, rc, err = timed(cmd, op)
                if rc != 0:
                    errs[ename] = err
                walls[ename].append(w)
                rss[ename].append(r)
                outs[ename] = op
        med = {e: statistics.median(v) for e, v in walls.items()}
        check = ''
        if name not in NO_CHECK and 'duck' in outs:
            want = rows_of(outs['duck'])
            bad = [e for e in outs if e != 'duck' and not same(want, rows_of(outs[e]))]
            check = 'ok' if not bad else 'DIFF:' + ','.join(bad)
        cells = []
        for e in engines:
            w = walls[e[0]]
            spread = f"+-{(max(w) - min(w)) / 2:4.2f}" if len(w) > 1 else ''
            cells.append(f"{med[e[0]]:7.2f}s{spread} {max(rss[e[0]]) / 2 ** 30:5.2f}G")
        ratio = '' if a.no_duck else f" {med[engines[-1][0]] / max(med['duck'], 1e-3):6.1f}x"
        print(f'{name:18} ' + ' '.join(f'{c:>{width}}' for c in cells) + ratio + '  ' + check, flush=True)
        for e, msg in errs.items():
            print(f'    {e} FAILED: {msg}', flush=True)
        results[name] = {'walls': walls, 'rss': rss, 'check': check, 'errors': errs}
    if a.json:
        with open(a.json, 'w') as f:
            json.dump(results, f, indent=1)
    # A run whose answers differ from DuckDB's, or whose engine failed, fails:
    # it printed DIFF and exited 0 (plans/testing/30, finding 12).
    wrong = [n for n, r in results.items() if r['check'].startswith('DIFF') or r['errors']]
    if wrong:
        print(f"FAILED: {', '.join(wrong)} answered other than DuckDB or did not run", flush=True)
        sys.exit(1)


def profile(a):
    """Run one query under JFR and print the frames most CPU samples are in."""
    os.makedirs(OUT, exist_ok=True)
    sql = dict((q[0], q[2]) for q in QUERIES)[a.query]
    jar = a.tf[0].split('=', 1)[1] if a.tf else DEFAULT_JAR
    jfr = os.path.join(OUT, f'{a.query}.jfr')
    jvm = a.jvm.split() + [f'-XX:StartFlightRecording=filename={jfr},settings=profile',
                           '-XX:FlightRecorderOptions=stackdepth=96']
    t0 = time.perf_counter()
    p = subprocess.run(tf_cmd(jar, sql, jvm), stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    print(f'wall {time.perf_counter() - t0:.2f}s exit {p.returncode}')
    jfr_tool = os.path.join(os.path.dirname(subprocess.run(['which', JAVA], capture_output=True, text=True).stdout.strip()
                                            or JAVA), 'jfr')
    text = subprocess.run([jfr_tool, 'print', '--stack-depth', '96', '--events', 'jdk.ExecutionSample', jfr],
                          stdout=subprocess.PIPE).stdout.decode('utf-8', 'replace')
    own, anywhere = collections.Counter(), collections.Counter()
    n = 0
    frame = re.compile(r'^\s+([\w$.<>/]+)\(')
    for block in text.split('jdk.ExecutionSample')[1:]:
        frames = ['.'.join(m.group(1).split('.')[-2:]) for m in map(frame.match, block.splitlines())
                  if m and 'line:' in m.string]
        if not frames:
            continue
        n += 1
        own[frames[0]] += 1
        for f in set(frames):
            anywhere[f] += 1
    print(f'{n} samples\n{"self%":>6} {"incl%":>6}  frame')
    for f, c in own.most_common(a.top):
        print(f'{100 * c / n:6.1f} {100 * anywhere[f] / n:6.1f}  {f}')


def prepare(_):
    """Derive the files the csv and small suites read, with DuckDB."""
    os.makedirs(os.path.join(DATA, 'ob3'), exist_ok=True)
    for day in ('06', '07', '08'):
        link = os.path.join(DATA, 'ob3', f'orderbook_2026-03-{day}.parquet')
        if not os.path.exists(link):
            os.symlink(f'{ARCHIVE}/orderbook/orderbook_2026-03-{day}.parquet', link)
    features = f"'{ARCHIVE}/features/ml_features_1m_v2.parquet'"
    subprocess.run(['duckdb', '-no-agent',
                    '-c', f"COPY (FROM '{ARCHIVE}/labels/trades.parquet') TO '{DATA}/trades.csv' (HEADER)",
                    '-c', f"COPY (SELECT market_id, epoch_ms(minute_bar) AS minute_ms, close_mid, mean_spread, "
                          f"close_spread, bar_volatility, total_volume, buy_volume, sell_volume, "
                          f"CAST(trade_count AS BIGINT) AS trade_count, order_flow_imbalance, "
                          f"CAST(target AS INTEGER) AS target, return_1m, bid_depth, ask_depth, depth_imbalance "
                          f"FROM {features}) TO '{DATA}/features.csv' (HEADER)",
                    '-c', f"COPY (SELECT market_id, epoch_ms(minute_bar) AS minute_ms, close_mid, mean_spread, "
                          f"bar_volatility, total_volume, CAST(trade_count AS BIGINT) AS trade_count, bid_depth, "
                          f"ask_depth FROM {features}) TO '{DATA}/ft2.parquet' (FORMAT parquet)"], check=True)
    print(f'wrote {DATA}')


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest='command', required=True)
    sub.add_parser('prepare')
    r = sub.add_parser('run')
    r.add_argument('--runs', type=int, default=3)
    r.add_argument('--only', default='')
    r.add_argument('--skip', default='')
    r.add_argument('--suite', default='ob,small,sn,csv')
    r.add_argument('--no-duck', action='store_true')
    r.add_argument('--json', default='')
    pr = sub.add_parser('profile')
    pr.add_argument('query')
    pr.add_argument('--top', type=int, default=30)
    for p in (r, pr):
        p.add_argument('--tf', action='append', default=[], help='name=path/to/transformer_deploy.jar')
        p.add_argument('--jvm', default='-XX:MaxRAMPercentage=75.0',
                       help="the JVM's flags; the default is the bazel-bin/transformer launcher's")
    a = ap.parse_args()
    {'prepare': prepare, 'run': run, 'profile': profile}[a.command](a)


if __name__ == '__main__':
    main()
