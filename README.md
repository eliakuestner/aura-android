# AURA Android Agent v2.0.0 (3-Stufen Tool-Architektur)

- **Universeller Geräte- & App-Scanner (`DeviceProfile.kt`):** Indexiert alle installierten Apps lokal (ohne 2800-Zeichen-Limit), erkennt automatisch Vanced/ReVanced/RVX-Medien-Apps sowie Hersteller-Standard-Apps (Samsung, Pixel u. a.) und löst App-Namen lokal auf.
- **Nativer Android-Tool-Katalog (`AndroidTools.kt`):** `open_app`, `send_whatsapp`, `create_calendar_event`, `play_music`, `open_youtube`, `compose_email`, `set_alarm`, `set_timer`, `navigate_maps`, `search_web` – erledigt Alltagsaufgaben direkt per System-Intent statt durch 10 Klick-Runden.
- **Lokale Fuzzy-Kontaktsuche (`ContactResolver.kt`):** Findet Kontakte trotz Emojis/Spitznamen rein lokal auf dem Gerät (Kontakte verlassen das Handy nie) und fragt bei mehrdeutigen Treffern direkt nach.
- **Kein lila Einfrieren mehr:** Harte Timeouts für Vision-Screenshots (4,5 s), Gesten (3 s) und Gemini-API-Aufrufe sowie garantierter `finally`-Reset.
