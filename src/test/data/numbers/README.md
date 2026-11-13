# Number texts other people wrote

## `parse-number-fxx/`

A stratified sample of Nigel Tao's
[parse-number-fxx-test-data](https://github.com/nigeltao/parse-number-fxx-test-data)
at commit `55d79b184b7d8fac2e143e89dc19b766ec4e54b8`, under the Apache License
2.0 (`parse-number-fxx/LICENSE`; copyright Google Inc., the repository's
`AUTHORS`). The repository's `data/` holds 5,299,993 lines in 14 files, 276
MB, each line a text and the bits it reads as: `f16 f32 f64 text`, the bits
in hex. `sample.txt` holds 50,488 of them, unchanged, 2.4 MB: every line of
each file of 4,000 lines or fewer, and 4,000 evenly spaced lines of each
larger one, so every source the corpus gathered (Freetype, double-conversion,
Wuffs, IBM's fpgen, fast_double_parser, fast_float, Ryu, RapidJSON, the
exhaustive float16 list, the curated cases and Remy Oudompheng's fptest) is
in it. `core:number_text_test` holds `NumberText` to each line's FLOAT and
DOUBLE bits; the whole set was run once offline (docs/testing.md says how and
what it found).

## `double-conversion/`

The shortest digits of 100,000 doubles and 10,000 floats Gay's `dtoa` gave,
from [google/double-conversion](https://github.com/google/double-conversion)'s
`test/cctest/gay-shortest.cc` and `gay-shortest-single.cc` at commit
`71b329c21e8255643e9c5a23e1013c6eba4f604b`, under its BSD 3-Clause licence
(`double-conversion/LICENSE`, copyright the V8 project authors). Each line is
an entry's value, its shortest digits and its decimal point, as the C++ source
writes them (`{1.3252057186783201350530603e-106, "13252057186783201", -105}`
became `1.3252057186783201350530603e-106 13252057186783201 -105`):
`shortest-single.txt` holds every float entry, 0.39 MB, and
`shortest-sample.txt` every fifth double entry, 20,000 of them, 1.08 MB; all
100,000 were run once offline. `sql/exec:sql_engine_test` holds the text the
engine prints a DOUBLE and a FLOAT as, by a CAST to STRING and in a CSV file,
to each entry's digits and point.
