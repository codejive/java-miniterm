"""Run the FFM backend in a controlling PTY with all standard streams redirected."""

import errno
import fcntl
import os
from pathlib import Path
import pty
import select
import signal
import struct
import subprocess
import sys
import tempfile
import termios
import time
import traceback


def run_child(command, directory, master, slave):
    try:
        os.chdir(directory)
        os.close(master)
        os.setsid()
        fcntl.ioctl(slave, termios.TIOCSCTTY, 0)
        os.close(slave)
        with open("input", "rb") as stdin, open("output", "wb") as stdout, open("error", "wb") as stderr:
            os.dup2(stdin.fileno(), 0)
            os.dup2(stdout.fileno(), 1)
            os.dup2(stderr.fileno(), 2)
            os.execv(command[0], command)
    except Exception:
        (directory / "launch-error").write_text(traceback.format_exc(), encoding="utf-8")
        os._exit(1)


def check_attached(command, directory):
    (directory / "input").write_text("redirected input\n", encoding="utf-8")
    # Keep the slave open like the shell that launches a redirected command.
    # Darwin releases the controlling terminal when the last slave descriptor closes.
    master, slave = pty.openpty()
    fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 31, 97, 0, 0))
    original_modes = termios.tcgetattr(slave)
    pid = os.fork()
    if pid == 0:
        run_child(command, directory, master, slave)

    transcript = bytearray()
    sent_q = sent_x = checked = False
    status = None
    try:
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            ready, _, _ = select.select([master], [], [], 0.1)
            if ready:
                try:
                    transcript.extend(os.read(master, 4096))
                except OSError as exc:
                    if exc.errno != errno.EIO:
                        raise

            # Raw mode keeps output processing, so the PTY's default ONLCR turns \n into \r\n.
            if not sent_q and b"READY\r\n" in transcript:
                raw_modes = termios.tcgetattr(slave)
                assert raw_modes[3] & (termios.ICANON | termios.ECHO) == 0
                assert raw_modes[1] == original_modes[1], "Raw mode changed output flags"
                os.write(master, b"q")
                sent_q = True
            if not sent_x and b"WAITING\r\n" in transcript:
                os.write(master, b"x")
                sent_x = True
            if not checked and (directory / "closed").exists():
                assert termios.tcgetattr(slave) == original_modes, "TTY modes were not restored"
                (directory / "checked").touch()
                checked = True

            done, result = os.waitpid(pid, os.WNOHANG)
            if done:
                status = result
                break

        assert status == 0, f"Child JVM failed or timed out (wait status {status})"
        assert sent_q and sent_x and checked
        expected = b"TTY string\r\nTTY bytes\r\nREADY\r\nWAITING\r\n"
        assert transcript == expected, repr(transcript)
        assert (directory / "output").read_bytes() == b"redirected output\n"
    except Exception:
        print(f"PTY transcript: {bytes(transcript)!r}", file=sys.stderr)
        for name in ("output", "error", "launch-error"):
            path = directory / name
            if path.exists():
                print(f"{name}: {path.read_text(errors='replace')}", file=sys.stderr)
        raise
    finally:
        if status is None:
            os.kill(pid, signal.SIGKILL)
            os.waitpid(pid, 0)
        os.close(slave)
        os.close(master)


def main():
    java, target = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve()
    classpath = os.pathsep.join(str(target / name) for name in ("test-classes", "classes"))
    command = [str(java), "--enable-native-access=ALL-UNNAMED", "-cp", classpath,
               "org.codejive.miniterm.TerminalRedirectionProbe"]
    with tempfile.TemporaryDirectory(prefix="miniterm-pty-") as directory:
        check_attached(command, Path(directory))
        subprocess.run(command + ["detached"], cwd=directory, stdin=subprocess.DEVNULL,
                       start_new_session=True, timeout=10, check=True)
    print("FFM PTY redirection, read deadlines, mode restoration and detached launch passed")


if __name__ == "__main__":
    main()
