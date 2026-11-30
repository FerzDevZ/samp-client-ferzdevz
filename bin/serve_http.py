#!/usr/bin/env python3
"""Static file server with HTTP Range support, stdlib only.

`python3 -m http.server` ignores ``Range``: it answers ``bytes=N-`` with ``200``
and the whole file from byte 0.  A phone resuming a 270 MB ``gta3.img`` then
starts over on every drop, which is what the DataSetupActivity logs showed
(re-download of ``lite/texdb/gta3.img`` plus ``ConnectionResetError``).

This server answers ``Range`` with ``206`` and streams bodies in 256 KiB
chunks, so a client can resume with ``curl -C -`` or an Android
``Range``/``ETag`` downloader instead of restarting.

    python3 bin/serve_http.py --directory cache --bind 127.0.0.1 --port 8000

Supported range forms: ``bytes=start-end``, ``bytes=start-``, ``bytes=-suffix``.
A malformed ``bytes`` range or one that starts at/after EOF gets ``416`` with
``Content-Range: bytes */size``.  Multiple ranges and non-``bytes`` units fall
back to a normal ``200`` (multipart/byteranges is not implemented; no client in
this repo sends it).
"""

from __future__ import annotations

import argparse
import functools
import ipaddress
import os
import socket
import sys
from http import HTTPStatus
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

CHUNK_SIZE = 256 * 1024
_UNSATISFIABLE = object()


def parse_range(header: str | None, size: int):
    """Return (start, end) inclusive, ``None`` to serve the whole file, or
    ``_UNSATISFIABLE`` when the header is valid but no byte can be served."""
    if not header:
        return None
    unit, sep, spec = header.strip().partition("=")
    if not sep or unit.strip().lower() != "bytes":
        return None
    spec = spec.strip()
    if not spec:
        return _UNSATISFIABLE
    if "," in spec:
        return None  # multipart/byteranges unsupported: fall back to 200
    first, dash, last = spec.partition("-")
    if not dash:
        return _UNSATISFIABLE
    first, last = first.strip(), last.strip()

    if not first:  # bytes=-suffix: the final `suffix` bytes
        if not last.isdigit():
            return _UNSATISFIABLE
        suffix = int(last)
        if suffix == 0 or size == 0:
            return _UNSATISFIABLE
        return max(0, size - suffix), size - 1

    if not first.isdigit():
        return _UNSATISFIABLE
    start = int(first)
    if start >= size:
        return _UNSATISFIABLE
    if not last:
        return start, size - 1
    if not last.isdigit():
        return _UNSATISFIABLE
    end = int(last)
    if end < start:
        return _UNSATISFIABLE
    return start, min(end, size - 1)


class RangeRequestHandler(SimpleHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "serve_http.py/1.0"

    def version_string(self):
        return self.server_version

    def __init__(self, *args, **kwargs):
        self._bytes_sent = 0
        self._bytes_to_send: int | None = None
        self._log_code = None
        super().__init__(*args, **kwargs)

    # --- request lifecycle -------------------------------------------------

    def handle_one_request(self):
        # Reset per request: this handler instance lives for the whole
        # keep-alive connection.
        self._bytes_sent = 0
        self._bytes_to_send = None
        self._log_code = None
        try:
            super().handle_one_request()
        finally:
            self._emit_log()

    def do_GET(self):
        f = None
        try:
            f = self.send_head()
            if f is not None:
                self.copyfile(f, self.wfile)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            # Normal when a phone cancels mid-download; drop the connection,
            # never print a traceback for it.
            self.close_connection = True
        finally:
            if f is not None:
                f.close()

    # --- headers -----------------------------------------------------------

    def send_head(self):
        path = self.translate_path(self.path)
        if os.path.isdir(path) or not os.path.isfile(path):
            self._bytes_to_send = None
            return super().send_head()  # redirect, index, listing or 404

        try:
            f = open(path, "rb")
        except OSError:
            self._bytes_to_send = None
            return super().send_head()

        try:
            fs = os.fstat(f.fileno())
            size = fs.st_size
            last_modified = self.date_time_string(fs.st_mtime)

            rng = parse_range(self.headers.get("Range"), size)
            if rng is not None and rng is not _UNSATISFIABLE:
                if_range = self.headers.get("If-Range")
                # Our clients do not send If-Range; if one does and the file
                # changed, send the whole file instead of a stale fragment.
                if if_range is not None and if_range.strip() != last_modified:
                    rng = None

            if rng is _UNSATISFIABLE:
                self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.send_header("Accept-Ranges", "bytes")
                self.end_headers()
                f.close()
                self._bytes_to_send = None
                return None

            if rng is None:
                start, end = 0, size - 1
                length = size
                status = HTTPStatus.OK
            else:
                assert isinstance(rng, tuple)
                start, end = rng
                length = end - start + 1
                status = HTTPStatus.PARTIAL_CONTENT

            self.send_response(status)
            self.send_header("Content-Type", self.guess_type(path))
            self.send_header("Accept-Ranges", "bytes")
            if rng is not None:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.send_header("Content-Length", str(length))
            self.send_header("Last-Modified", last_modified)
            self.end_headers()

            if start:
                f.seek(start)
            self._bytes_to_send = length
            return f
        except BaseException:
            f.close()
            self._bytes_to_send = None
            raise

    def end_headers(self):
        # HTTP/1.1 keeps the connection open by default; say so explicitly
        # unless this response already carries a Connection header or the
        # connection is going away.
        if (
            getattr(self, "request_version", "HTTP/1.1") >= "HTTP/1.1"
            and not getattr(self, "close_connection", False)
            and not self._header_sent("Connection")
        ):
            self.send_header("Connection", "keep-alive")
        super().end_headers()

    def _header_sent(self, name: str) -> bool:
        token = name.lower().encode("latin-1") + b":"
        return any(
            line.lower().startswith(token)
            for line in getattr(self, "_headers_buffer", [])
            if isinstance(line, bytes)
        )

    # --- body --------------------------------------------------------------

    def copyfile(self, source, outputfile):
        """Stream at most 256 KiB per read/write; honour the range limit."""
        remaining = self._bytes_to_send
        while remaining is None or remaining > 0:
            want = CHUNK_SIZE if remaining is None else min(CHUNK_SIZE, remaining)
            chunk = source.read(want)
            if not chunk:
                break
            outputfile.write(chunk)
            self._bytes_sent += len(chunk)
            if remaining is not None:
                remaining -= len(chunk)

    # --- logging -----------------------------------------------------------

    def log_request(self, code="-", size="-"):
        # Deferred: the real byte count is only known after the body is sent.
        self._log_code = code

    def log_error(self, format, *args):
        self._log_code = self._log_code or "error"

    def _emit_log(self):
        code = self._log_code
        if code is None:
            return
        if isinstance(code, HTTPStatus):
            code = code.value
        sys.stdout.write(
            '%s - - [%s] "%s" %s %d\n'
            % (
                self.address_string(),
                self.log_date_time_string(),
                self.requestline,
                code,
                self._bytes_sent,
            )
        )
        sys.stdout.flush()


class RangeHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def handle_error(self, request, client_address):
        exc = sys.exc_info()[1]
        if isinstance(
            exc, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError)
        ):
            return  # client went away; normal for a cancelled download
        super().handle_error(request, client_address)


class RangeHTTPServerV6(RangeHTTPServer):
    address_family = socket.AF_INET6


def _bind_address(value: str) -> str:
    host = value.strip()
    if host.startswith("[") and host.endswith("]"):
        host = host[1:-1]
    if not host:
        raise argparse.ArgumentTypeError("--bind needs an address")
    try:
        return str(ipaddress.ip_address(host))
    except ValueError:
        pass
    try:
        infos = socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)
    except socket.gaierror as exc:
        raise argparse.ArgumentTypeError(f"--bind {value!r} is not a resolvable address ({exc})")
    if not infos:
        raise argparse.ArgumentTypeError(f"--bind {value!r} resolves to nothing")
    return host


def _port(value: str) -> int:
    try:
        port = int(value)
    except (TypeError, ValueError):
        raise argparse.ArgumentTypeError("--port needs a number")
    if not 1 <= port <= 65535:
        raise argparse.ArgumentTypeError(f"--port out of range 1-65535: {port}")
    return port


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Static file server with HTTP Range/206 support (stdlib only).",
        epilog="Used by bin/serve-data.sh to serve the built game cache.",
    )
    parser.add_argument("--directory", default=os.getcwd(), help="root directory (default: cwd)")
    parser.add_argument("--bind", default="127.0.0.1", type=_bind_address,
                        help="address to listen on (default: 127.0.0.1)")
    parser.add_argument("--port", default=8000, type=_port, help="TCP port (default: 8000)")
    args = parser.parse_args(argv)

    root = os.path.abspath(args.directory)
    if not os.path.isdir(root):
        parser.error(f"--directory is not a directory: {args.directory}")

    handler = functools.partial(RangeRequestHandler, directory=root)
    server_cls = RangeHTTPServerV6 if ":" in args.bind else RangeHTTPServer
    try:
        server = server_cls((args.bind, args.port), handler)
    except OSError as exc:
        sys.stderr.write(f"FAIL: cannot listen on {args.bind}:{args.port}: {exc}\n")
        return 1

    host = f"[{args.bind}]" if ":" in args.bind else args.bind
    sys.stdout.write(
        f"serving {root}\nbound to {host} on port {args.port}, "
        f"Range enabled (206), {CHUNK_SIZE // 1024} KiB chunks\n"
    )
    sys.stdout.flush()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        sys.stdout.write("\nstopped\n")
        sys.stdout.flush()
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
