"""Raport urządzeń Home Assistanta do przygotowania panelu i automatyzacji.

Tylko czyta: rejestry z katalogu .storage i ostatnie stany z bazy historii.
Niczego nie zmienia w Home Assistancie i niczego nie wysyła.
Nie otwiera plików z hasłami i tokenami (core.config_entries, auth, secrets.yaml).
"""

import json
import os
import re
import sqlite3
import sys
from collections import defaultdict
from pathlib import Path

POMIJANE_DOMENY = {"person", "zone", "device_tracker", "conversation", "tts", "stt", "ai_task"}
ZNANE_STANY = {
    "on", "off", "unavailable", "unknown", "open", "closed", "opening", "closing",
    "idle", "streaming", "recording", "home", "not_home", "playing", "paused",
    "standby", "heat", "cool", "auto", "heat_cool", "dry", "fan_only",
    "docked", "cleaning", "returning", "error", "locked", "unlocked",
}
MASKI = (
    (re.compile(r"[\w.+-]+@[\w-]+\.[\w.-]+"), "<e-mail>"),
    (re.compile(r"\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b"), "<mac>"),
    (re.compile(r"\b\d{1,3}(?:\.\d{1,3}){3}\b"), "<ip>"),
)


def czysc(tekst):
    tekst = " ".join(str(tekst or "").split())
    for wzor, zamiana in MASKI:
        tekst = wzor.sub(zamiana, tekst)
    return tekst


def rejestr(katalog, nazwa):
    plik = katalog / ".storage" / nazwa
    if not plik.exists():
        return {}
    return json.loads(plik.read_text(encoding="utf-8"))["data"]


def ostatnie_stany(katalog):
    baza = katalog / "home-assistant_v2.db"
    if not baza.exists():
        return {}, "brak bazy historii"
    zapytanie = """
        SELECT m.entity_id, s.state FROM states_meta m
        JOIN states s ON s.state_id = (
            SELECT state_id FROM states WHERE metadata_id = m.metadata_id
            ORDER BY last_updated_ts DESC LIMIT 1)
    """
    try:
        polaczenie = sqlite3.connect(f"{baza.resolve().as_uri()}?mode=ro", uri=True, timeout=10)
        try:
            return dict(polaczenie.execute(zapytanie)), None
        finally:
            polaczenie.close()
    except sqlite3.Error as blad:
        return {}, f"nie udało się odczytać historii ({type(blad).__name__})"


def opis_stanu(encja, stan):
    """Pokazuje tylko stany, które nie mogą być sekretem ani danymi osobowymi."""
    if stan is None:
        return "?"
    if stan in ZNANE_STANY:
        return stan
    jednostka = encja.get("unit_of_measurement")
    if jednostka:
        try:
            float(stan)
            return f"{stan} {jednostka}"
        except ValueError:
            pass
    return "(ukryty)"


def raport(katalog):
    encje = rejestr(katalog, "core.entity_registry").get("entities", [])
    dane_urzadzen = rejestr(katalog, "core.device_registry")
    urzadzenia = {}
    for klucz, lista in dane_urzadzen.items():
        if isinstance(lista, list) and not klucz.startswith("deleted"):
            urzadzenia.update({u["id"]: u for u in lista if isinstance(u, dict) and "id" in u})
    obszary = {
        o["id"]: czysc(o["name"])
        for o in rejestr(katalog, "core.area_registry").get("areas", [])
    }
    stany, uwaga = ostatnie_stany(katalog)

    grupy = defaultdict(list)
    ukryte = defaultdict(int)
    wylaczone = 0
    for encja in encje:
        if encja["entity_id"].split(".")[0] in POMIJANE_DOMENY:
            continue
        if encja.get("disabled_by"):
            wylaczone += 1
            continue
        klucz = encja.get("device_id")
        klasa = encja.get("device_class") or encja.get("original_device_class")
        if encja.get("hidden_by") or (encja.get("entity_category") and klasa != "battery"):
            ukryte[klucz] += 1
            continue
        grupy[klucz].append((encja, klasa))

    def obszar(urzadzenie):
        while urzadzenie:
            if urzadzenie.get("area_id"):
                return obszary.get(urzadzenie["area_id"], "?")
            urzadzenie = urzadzenia.get(urzadzenie.get("parent_device_id"))
        return "BEZ OBSZARU"

    def nazwa(urzadzenie):
        return czysc(urzadzenie.get("name_by_user") or urzadzenie.get("name")) or "bez nazwy"

    linie = ["=== RAPORT HA, POCZATEK ===", "OBSZARY: " + (", ".join(sorted(obszary.values())) or "brak")]
    if uwaga:
        linie.append(f"UWAGA: {uwaga}, stany oznaczone jako ?")
    for klucz in sorted(
        set(grupy) | set(ukryte),
        key=lambda k: (k is None, obszar(urzadzenia.get(k)), nazwa(urzadzenia.get(k, {})).lower()),
    ):
        urzadzenie = urzadzenia.get(klucz)
        if urzadzenie:
            model = czysc(urzadzenie.get("model"))
            linie.append("")
            linie.append(f"[{obszar(urzadzenie)}] {nazwa(urzadzenie)}" + (f" | {model}" if model else ""))
        else:
            linie.extend(["", "[BEZ URZADZENIA]"])
        for encja, klasa in sorted(grupy.get(klucz, []), key=lambda p: p[0]["entity_id"]):
            pola = [encja["entity_id"], opis_stanu(encja, stany.get(encja["entity_id"])), encja["platform"]]
            if klasa:
                pola.append(klasa)
            wlasna = czysc(encja.get("name") or encja.get("original_name"))
            if wlasna:
                pola.append(wlasna)
            if encja.get("area_id"):
                pola.append("obszar: " + obszary.get(encja["area_id"], "?"))
            linie.append("  " + " | ".join(pola))
        if ukryte.get(klucz):
            linie.append(f"  (+{ukryte[klucz]} ustawien i diagnostyki)")
    linie.extend(["", f"RAZEM: {sum(map(len, grupy.values()))} encji, {wylaczone} wylaczonych", "=== RAPORT HA, KONIEC ==="])
    return "\n".join(linie)


def main():
    katalog = Path(sys.argv[1] if len(sys.argv) > 1 else "/var/lib/homeassistant")
    if not (katalog / ".storage" / "core.entity_registry").exists():
        sys.exit(f"Nie widzę Home Assistanta w {katalog}. Uruchom to w terminalu „Alpine Linux”.")
    tekst = raport(katalog)
    wynik = Path.home() / "ha_raport.txt"
    with open(os.open(wynik, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as plik:
        plik.write(tekst + "\n")
    print(tekst)
    print(f"\nKopia: {wynik}")


if __name__ == "__main__":
    main()
