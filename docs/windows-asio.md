# ASIO on Windows (optional, not shipped)

Fidelis plays through WASAPI exclusive mode, which already sends the file's samples unchanged to
the driver. ASIO is not needed for bit-perfect playback.

Some interfaces only expose their best paths through ASIO. Steinberg's licence lets you build
against the ASIO SDK but forbids redistributing it. So Fidelis:

- never includes ASIO in release builds or in CI;
- keeps a cargo feature `asio` in `windows/fidelis-audio` that stops the build with an
  explanation unless a backend is written locally against your own copy of the SDK;
- reports the output it actually used (WASAPI exclusive or shared) in the playback report.

To experiment locally: download the SDK from Steinberg yourself, put it outside this repository,
and add an `asio` backend module behind that feature. Never commit SDK files.
