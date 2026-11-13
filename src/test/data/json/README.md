# JSON texts other people wrote

`JSONTestSuite/` holds the test files of Nicolas Seriot's
[JSONTestSuite](https://github.com/nst/JSONTestSuite) at commit
`1ef36fa01286573e846ac449e8683f8833c5b26a`, as they are there, under the MIT
licence (`JSONTestSuite/LICENSE`): all of `test_parsing/` (95 `y_` files, which
a parser must read, 188 `n_` files, which it must refuse, and 35 `i_` files,
which it may do either with) and all 22 of `test_transform/` (texts parsers
read differently: numbers past a double, keys that differ by normalization or
are written twice, invalid code points, an escaped NUL). Nothing of the
suite's parsers, results or scripts is here.

`MANIFEST` pins what the engine does with each `i_` file and each
`test_transform` file, one line a file, tab-separated: the file, `read` or
`refused`, the value as `Json.write` writes it back (`-` where it is too long
to pin) or the words its refusal holds, and the reason. `core:json_test`
(`JsonTestSuiteTest`) reads every file through `core/TextFile`, the one door a
text file is read by (a byte-order mark skipped, bytes that are not UTF-8
refused at their offset), and `core/Json`: each `y_` file is read and written
back equal, each `n_` file refused at a position, and each pinned file as its
line says.

Budget: 0.35 MB.
