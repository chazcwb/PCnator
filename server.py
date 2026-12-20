"""PCnator - controle remoto do PC pelo celular (mouse, teclado, volume e desligar) via Wi-Fi.

Uso:  python server.py
Depois abra no celular o endereço mostrado no console e digite o PIN.
"""
import asyncio
import ctypes
import hmac
import json
import os
import random
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

from aiohttp import WSMsgType, web

FROZEN = getattr(sys, "frozen", False)  # True quando empacotado como .exe
# BASE: onde ficam arquivos do usuário (pin.txt), ao lado do .exe ou do script
BASE = Path(sys.executable).resolve().parent if FROZEN else Path(__file__).resolve().parent
# RES: onde fica o index.html (dentro do .exe quando empacotado)
RES = Path(sys._MEIPASS) if FROZEN else BASE
PORT = int(os.environ.get("PORT", "8765"))
IS_WIN = os.name == "nt"
BACKGROUND = "--background" in sys.argv  # iniciado pelo Windows: sem janela
DISCOVERY_PORT = 8766


# --------------------------------------------------------------------------
# PIN (gerado na primeira execução e guardado em pin.txt)
# --------------------------------------------------------------------------
def load_pin() -> str:
    f = BASE / "pin.txt"
    if f.exists():
        p = f.read_text().strip()
        if p:
            return p
    p = f"{random.SystemRandom().randrange(1_000_000):06d}"
    f.write_text(p)
    return p


PIN = load_pin()
FAILS = {}  # ip -> (tentativas, bloqueado_até)


def is_locked(ip: str) -> bool:
    return time.time() < FAILS.get(ip, (0, 0))[1]


def register_fail(ip: str) -> None:
    count, until = FAILS.get(ip, (0, 0))
    count += 1
    if count >= 5:
        until, count = time.time() + 60, 0
    FAILS[ip] = (count, until)


# --------------------------------------------------------------------------
# Backend de entrada (Windows via ctypes, sem dependências extras)
# --------------------------------------------------------------------------
BTN = {"l": (0x0002, 0x0004), "r": (0x0008, 0x0010), "m": (0x0020, 0x0040)}
ME_MOVE, ME_WHEEL, ME_HWHEEL = 0x0001, 0x0800, 0x1000
KEYEVENTF_EXTENDED, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE = 0x1, 0x2, 0x4

# nome -> (código virtual, tecla estendida)
KEYS = {
    "enter": (0x0D, False), "backspace": (0x08, False), "tab": (0x09, False),
    "esc": (0x1B, False), "space": (0x20, False),
    "left": (0x25, True), "up": (0x26, True), "right": (0x27, True), "down": (0x28, True),
    "delete": (0x2E, True), "home": (0x24, True), "end": (0x23, True),
    "pageup": (0x21, True), "pagedown": (0x22, True),
    "vol_up": (0xAF, False), "vol_down": (0xAE, False), "mute": (0xAD, False),
    "playpause": (0xB3, False), "next": (0xB0, False), "prev": (0xB1, False),
}

if IS_WIN:
    from ctypes import wintypes

    user32 = ctypes.windll.user32

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG),
                    ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
                    ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.c_size_t)]

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
                    ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
                    ("dwExtraInfo", ctypes.c_size_t)]

    class HARDWAREINPUT(ctypes.Structure):
        _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD),
                    ("wParamH", wintypes.WORD)]

    class _INPUT_UNION(ctypes.Union):
        _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

    class INPUT(ctypes.Structure):
        _fields_ = [("type", wintypes.DWORD), ("ii", _INPUT_UNION)]

    def _mouse(flags, dx=0, dy=0, data=0):
        user32.mouse_event(flags, dx, dy, data, 0)

    def _key(vk, extended=False):
        flags = KEYEVENTF_EXTENDED if extended else 0
        user32.keybd_event(vk, 0, flags, 0)
        user32.keybd_event(vk, 0, flags | KEYEVENTF_KEYUP, 0)

    def _unicode_unit(unit):
        arr = (INPUT * 2)()
        for i, flags in enumerate((KEYEVENTF_UNICODE, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP)):
            arr[i].type = 1  # INPUT_KEYBOARD
            arr[i].ii.ki = KEYBDINPUT(0, unit, flags, 0, 0)
        user32.SendInput(2, arr, ctypes.sizeof(INPUT))

else:  # modo de teste em Linux/Mac: apenas registra os comandos
    LOG = []

    def _mouse(flags, dx=0, dy=0, data=0):
        LOG.append(("mouse", flags, dx, dy, data))
        print("[sim] mouse", flags, dx, dy, data)

    def _key(vk, extended=False):
        LOG.append(("key", vk, extended))
        print("[sim] key", hex(vk), extended)

    def _unicode_unit(unit):
        LOG.append(("char", unit))
        print("[sim] char", repr(chr(unit)))


def do_move(dx, dy):
    _mouse(ME_MOVE, dx, dy)


def do_button(b, state):
    down, up = BTN[b]
    _mouse(down if state == "down" else up)


def do_click(b):
    down, up = BTN[b]
    _mouse(down)
    _mouse(up)


def do_scroll(v=0, h=0):
    if v:
        _mouse(ME_WHEEL, 0, 0, v)
    if h:
        _mouse(ME_HWHEEL, 0, 0, h)


def do_key(name, repeat=1):
    vk, ext = KEYS[name]
    for _ in range(repeat):
        _key(vk, ext)


def do_text(text):
    for ch in text[:2000]:
        if ch == "\n":
            do_key("enter")
        elif ch == "\r":
            continue
        else:
            data = ch.encode("utf-16-le")
            for (unit,) in struct.iter_unpack("<H", data):
                _unicode_unit(unit)


def power(action):
    """Desliga o PC em 10 s (dá tempo de cancelar pelo celular)."""
    if action == "off":
        cmd = ["shutdown", "/s", "/t", "10", "/c", "PCnator: desligando em 10 segundos"]
    elif action == "cancel":
        cmd = ["shutdown", "/a"]
    else:
        return
    if IS_WIN:
        subprocess.Popen(cmd, creationflags=0x08000000)  # CREATE_NO_WINDOW
    else:  # nunca desliga de verdade fora do Windows
        LOG.append(("power", action))
        print("[sim] power", action)


def hide_console():
    if IS_WIN:
        hwnd = ctypes.windll.kernel32.GetConsoleWindow()
        if hwnd:
            ctypes.windll.user32.ShowWindow(hwnd, 0)


def register_autostart():
    """Faz o PCnator.exe iniciar junto com o Windows (só quando empacotado)."""
    if not (IS_WIN and FROZEN):
        return False
    try:
        import winreg
        key = winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                             r"Software\Microsoft\Windows\CurrentVersion\Run", 0,
                             winreg.KEY_SET_VALUE)
        winreg.SetValueEx(key, "PCnator", 0, winreg.REG_SZ, f'"{sys.executable}" --background')
        winreg.CloseKey(key)
        return True
    except OSError as exc:
        print("Nao consegui registrar a inicializacao:", exc)
        return False


def clamp(value, lo, hi):
    return max(lo, min(hi, value))


def num(value, default=0):
    try:
        return int(round(float(value)))
    except (TypeError, ValueError):
        return default


VOLUME = {"up": "vol_up", "down": "vol_down", "mute": "mute"}


def dispatch(d):
    t = d.get("t")
    if t == "m":
        dx, dy = clamp(num(d.get("dx")), -600, 600), clamp(num(d.get("dy")), -600, 600)
        if dx or dy:
            do_move(dx, dy)
    elif t == "c":
        if d.get("b") in BTN:
            do_click(d["b"])
    elif t == "b":
        if d.get("b") in BTN and d.get("s") in ("down", "up"):
            do_button(d["b"], d["s"])
    elif t == "s":
        do_scroll(clamp(num(d.get("v")), -1200, 1200), clamp(num(d.get("h")), -1200, 1200))
    elif t == "v":
        name = VOLUME.get(d.get("a"))
        if name:
            do_key(name, clamp(num(d.get("n"), 1), 1, 25))
    elif t == "k":
        if d.get("key") in KEYS:
            do_key(d["key"], clamp(num(d.get("n"), 1), 1, 50))
    elif t == "power":
        power(d.get("a"))
    elif t == "txt":
        text = d.get("text")
        if isinstance(text, str):
            do_text(text)


# --------------------------------------------------------------------------
# Servidor HTTP + WebSocket
# --------------------------------------------------------------------------
async def index(request):
    return web.FileResponse(RES / "index.html", headers={"Cache-Control": "no-store"})


async def ws_handler(request):
    ws = web.WebSocketResponse(heartbeat=20, max_msg_size=64 * 1024)
    await ws.prepare(request)
    ip = request.remote or "?"
    authed = False
    async for msg in ws:
        if msg.type != WSMsgType.TEXT:
            continue
        try:
            data = json.loads(msg.data)
        except ValueError:
            continue
        if not isinstance(data, dict):
            continue
        if not authed:
            if data.get("t") != "auth":
                continue
            if is_locked(ip):
                await ws.send_json({"t": "locked"})
                break
            if hmac.compare_digest(str(data.get("pin", "")), PIN):
                authed = True
                FAILS.pop(ip, None)
                await ws.send_json({"t": "ok"})
                print(f"[+] conectado: {ip}")
            else:
                register_fail(ip)
                await asyncio.sleep(1)
                await ws.send_json({"t": "bad"})
            continue
        if data.get("t") == "quit":
            await ws.send_json({"t": "bye"})
            asyncio.get_running_loop().call_later(0.4, os._exit, 0)
            continue
        try:
            dispatch(data)
        except Exception as exc:  # nunca derrubar o servidor por um comando ruim
            print("erro no comando:", exc)
    if authed:
        print(f"[-] desconectado: {ip}")
    return ws


class Discovery(asyncio.DatagramProtocol):
    """Responde ao app procurando o PC na rede (o IP pode mudar)."""

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, addr):
        if data.strip() == b"PCNATOR?":
            self.transport.sendto(f"PCNATOR!{PORT}".encode(), addr)


async def start_discovery(app):
    try:
        loop = asyncio.get_running_loop()
        await loop.create_datagram_endpoint(Discovery, local_addr=("0.0.0.0", DISCOVERY_PORT))
    except OSError as exc:
        print("Descoberta automatica indisponivel:", exc)


def local_ips():
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))  # não envia nada, só descobre a interface
        ips.append(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127."):
                ips.append(ip)
    except OSError:
        pass
    return ips


def main():
    if BACKGROUND:
        hide_console()
    if IS_WIN:
        ctypes.windll.kernel32.SetConsoleTitleW("PCnator")
    autostart = register_autostart()
    app = web.Application()
    app.router.add_get("/", index)
    app.router.add_get("/ws", ws_handler)
    app.on_startup.append(start_discovery)
    print("=" * 52)
    print(" PCnator - controle remoto do PC")
    print("=" * 52)
    for ip in local_ips():
        print(f" IP do PC:  {ip}   (porta {PORT})")
    print(f" PIN: {PIN}   (arquivo pin.txt)")
    if autostart:
        print(" Inicia sozinho com o Windows (sem janela).")
    print(" Pode minimizar esta janela. Para encerrar: Gerenciador de")
    print(" Tarefas > PCnator, ou 'Encerrar servidor' nos Ajustes do app.")
    print("=" * 52)
    web.run_app(app, host="0.0.0.0", port=PORT, print=None, access_log=None)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except OSError as exc:
        if not BACKGROUND:
            print("\nO PCnator ja esta rodando neste PC (porta ocupada).", exc)
            input("Pressione Enter para fechar...")
    except Exception as exc:  # mantém a janela aberta para dar para ler o erro
        if not BACKGROUND:
            print("\nERRO:", exc)
            input("Pressione Enter para fechar...")
