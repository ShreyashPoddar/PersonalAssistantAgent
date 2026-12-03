import threading
import time

import server


def test_sets_disjoint():
    assert not (server.FOREGROUND & server.BACKGROUND)
    assert "/guest" in server.FOREGROUND and "/extract" in server.BACKGROUND


def test_background_waits_for_reply():
    done = []
    with server._GATE:
        server._BUSY[0] += 1

    def bg():
        with server._GATE:
            server._GATE.wait_for(lambda: server._BUSY[0] == 0, timeout=5)
        done.append(time.monotonic())

    t = threading.Thread(target=bg)
    t.start()
    time.sleep(0.3)
    assert not done            # still held back while the reply is in flight
    released = time.monotonic()
    with server._GATE:
        server._BUSY[0] -= 1
        server._GATE.notify_all()
    t.join(2)
    assert done and done[0] >= released
