# Text other people wrote

`UTF-8-test.txt` is Markus Kuhn's "UTF-8 decoder capability and stress test"
(<https://www.cl.cam.ac.uk/~mgk25/ucs/examples/UTF-8-test.txt>, 2015-08-28),
as it is there, 22,781 bytes, under the Creative Commons Attribution 4.0
licence (CC BY 4.0) its third line states: "Markus Kuhn
<http://www.cl.cam.ac.uk/~mgk25/> - 2015-08-28 - CC BY 4.0". Its lines are
correct, malformed and otherwise unusual UTF-8: every line is read as a CSV
field by `read/csv:csv_byte_parser_test`, at a buffer of a byte and up, and
must be text exactly where the JDK's UTF-8 decoder, set to report, decodes it.
