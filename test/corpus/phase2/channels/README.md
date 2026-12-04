# P2-M2 channel differential corpus

Go programs exercising channel + select semantics. Each has a
gc-recorded `.expected` file (stdout; panic programs assert the panic
message in the test).

`ChannelDifferentialTest` executes mechanical Java translations on the
user-space scheduler and diffs byte-for-byte. Translation convention is
documented in the test's javadoc.
