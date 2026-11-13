# Parquet files other programs wrote

Files of [apache/parquet-testing](https://github.com/apache/parquet-testing) at
commit `eedfad3f086678d282a00d8ff3cf8932d5d29af5` (2026-10-27), as they are
there, under the Apache License 2.0 (`LICENSE.txt`, upstream's), written by
parquet-cpp, Arrow, parquet-mr, parquet-rs, Impala, Spark and others
(`bad_data/` holds files that once crashed a reader); and files pyarrow wrote
for this repo (`pyarrow/`). `MANIFEST` says what the engine does with each,
and `read/parquet:parquet_testing_test` holds every file to its line.

## What is here

`data/` and `bad_data/` are upstream's; `pyarrow/` is this repo's own (below);
`arrow-testing/` and `duckdb/` are two fuzzers' finds (last section).

- `bad_data/`: all 24 files (`variants/` included).
- `data/`: every file of upstream's `data/` under 100 KB (74, the encrypted
  ones among them); `overflow_i16_page_cnt.parquet` (more pages in a chunk
  than an INT16 counts), `alltypes_tiny_pages.parquet` (page indexes) and
  `alp_extended.zstd.parquet` (the ALP encoding); `aes256/`, all five; two of
  `geospatial/` (a `GEOMETRY` and a `GEOGRAPHY` column); and the four
  `*_expect.csv`, upstream's own reading of the four files beside them.
- Left out: the `_larger` copies, `alltypes_tiny_pages_plain.parquet`, the
  rest of `geospatial/`, `variant/`, `shredded_variant/`, the bloom filter
  binaries and upstream's READMEs.
- `pyarrow/`: 26 files pyarrow 26.0.0 (parquet-cpp-arrow 26.0.0) wrote
  with `pyarrow/make_files.py`, run once outside the build, one or a few for
  each row of the README's parquet type table and each layout the reader
  must meet: every codec pyarrow writes (`BROTLI` refused), data pages v1
  and v2 with and without a dictionary, the delta and byte-stream-split
  encodings, every integer width signed and unsigned at its edges, `FLOAT`,
  `DOUBLE` and `FLOAT16` at NaN, the infinities, -0.0 and their smallest
  subnormal, decimals stored as `INT32`, `INT64` and `FIXED_LEN_BYTE_ARRAY`
  (`BINARY` is upstream's `byte_array_decimal.parquet`), dates from year 1 to
  9999, timestamps in seconds, milliseconds, microseconds and nanoseconds,
  marked UTC and local, as `INT96`, and nanoseconds that are no whole
  microsecond either side of 1970, text past the BMP, a dictionary-typed
  column, bytes of each kind, NULLs at pages' edges, a column of only NULLs,
  pyarrow's null type, a file of no rows, and a CRC on every page. 90 KB.
- `expect/`: the engine's CSV text of each file it reads (below); files
  holding one table share one.

Budget: 2.7 MB here (2.2 MB of parquet, 0.3 MB of upstream's expect CSVs,
0.15 MB of `expect/`), of the 3 MB plans/testing/13 allows its fixtures in
all. A file added past it needs that plan's budget raised first.

## How each line of MANIFEST was made

Each file was read twice, once by the engine (`transformer query --table
t=<file> --format jsonl "SELECT COUNT(*) ...; SELECT * FROM t"`) and once by
pyarrow 26.0.0, in a process of its own, outside the repo; each value was
compared by type (a `FLOAT` as a 32-bit float, a timestamp as its
microseconds, a `BINARY` as its bytes, an `INT96` read by pyarrow in
microseconds), and the engine's `COUNT(*)` with its rows.

- `reads`: the engine read every value equal to pyarrow's. The expect file is
  then the engine's CSV text of `SELECT * FROM t` (`--format csv`), frozen,
  gzipped when past 8 KB; the four upstream `*_expect.csv` are used as they
  are, their values compared and their header not (one names a column with a
  space before it, another without the colon the file has).
- `refused by-design <id>`: the engine refuses the file by a rule of the
  ledger in `docs/gotchas.md` ("Answers that differ from other engines by
  design"), whose refusal text the message must hold; pyarrow reads most of
  these (nested columns, `TIME`, `GEOMETRY`, a corrupt page CRC).
- `refused <text>`: the file is refused for what it is (encrypted, corrupt,
  an encoding no reader here decodes), with that text. "held" marks one
  pyarrow reads: a finding no decision covers yet.

A line is remade when the engine's reading of its file changes on purpose:
compare the engine's reading with pyarrow's again, as above, and only then
write the expect file anew. Two readers agreeing is the bar, so a value both
read wrong stays wrong here.

## The fuzzers' finds: `arrow-testing/` and `duckdb/`

Files other readers' fuzzers made, each of which once crashed or misled a
reader, vendored for plans/testing/23 (W4), every one held to a line of
`MANIFEST` and read or refused within the bounds of the mutation property
(15 s, and under 128 MB allocated on every thread):

- `arrow-testing/`: apache/arrow-testing at commit
  `5a26d35785ff8761e56d79eebff971f6f737e18c` (2026-10-22), Apache License 2.0
  (`arrow-testing/LICENSE.txt`, upstream's): all of `data/parquet/fuzzing`
  (137 files and its README) and `data/parquet/encoding-fuzzing` (5 and its
  README), as they are there, named as Arrow's fuzzers named them, most with
  no extension. 3.8 MB.
- `duckdb/`: duckdb/duckdb at commit
  `8d84c776a3718c9a2d28dc2c0ed0e9421265237e` (2026-11-13), MIT License
  (`duckdb/LICENSE`, upstream's): all of `data/parquet-testing/broken` (34),
  `corrupt` (24), `afl` (8), `oob_gzip` (8, four of them gzip files, not
  parquet) and `invalid_decimal` (6). 0.34 MB.

Their lines are `reads <rows>` (18: the file reads that many rows, `COUNT(*)`
as many; their values, a fuzzer's, are held to no other reader) or a refusal,
`refused by-design <id>` (40) where a ledger rule refuses it, else `refused
<text>` (164), each in the reader's words. Before plans/testing/23 one of them
(`duckdb/broken/crafted_rowgroup_huge_columns.parquet`) ran the reader's heap
out; every other file was read or refused as it is now, and the three of
`duckdb/oob_gzip/` whose gzip members end without their trailer read as they
did. `duckdb/corrupt/rle_truncated_literal_run.parquet`, whose bit-packed run
of booleans runs past its page, read with the missing values false, as DuckDB
reads it, and is refused now (W6), as pyarrow refuses it. The 222 files are 4.1 MB, within the 5 MB plans/testing/23 allowed them
(its decision 3, taken as recommended while the user was away (2026-11-10),
not yet confirmed), apart from plans/testing/13's budget above.

