# For log.sh: runs a command with a terminal for its stdin, stdout and stderr (as when a user runs Fornax in one), and
# prints what it wrote there. Python's standard library only; POSIX.  log_pty.py <command> [arg ...]
import os, pty, subprocess, sys
m, s = pty.openpty()
p = subprocess.Popen(sys.argv[1:], stdin=s, stdout=s, stderr=s, close_fds=True)
os.close(s)
out = b""
while True:
    try:
        d = os.read(m, 65536)
    except OSError:  # EIO: the command and every process that held the terminal have ended
        break
    if not d:
        break
    out += d
p.wait()
sys.stdout.buffer.write(out)
