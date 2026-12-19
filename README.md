# AURA Android Agent v1.2.0 (Material You Edition)

- **Hardcodierter „Letzter-Schritt“-Wächter in Kotlin:** Lehnt `done: true` automatisch ab, wenn noch offene Buttons (*Posten, Senden, Speichern, Abspielen*) sichtbar sind oder gerade erst getippt wurde, und nennt der KI die exakte Element-ID.
- **Echtzeit-Tastatur-Erkennung + `ACTION_IME_ENTER`:** Die Gedanken-Pille gleitet sofort nach oben, sobald die Tastatur oder ein unteres Eingabefeld aktiv ist; Suchen/Enter wird direkt am Eingabefeld ausgelöst.
- **Modernes Material-You-Design:** Alle Overlays (Kamera-Eingabe, Gedanken-Pille, Abschluss-Karte) nutzen dynamische Systemfarben – ohne `#`-Badge, ohne Punkte, ohne Neon-Rahmen.
- **Freier Bildschirm hinter der Abschluss-Karte & touch-durchlässige Toasts:** Die Ergebnis-Karte nutzt ein kompaktes unteres Fenster, sodass du die App dahinter jederzeit weiterbedienen kannst; nach dem roten `✕` blockiert kein Toast mehr.
- **Repariertes Folge-Prompt-Feld:** Feste Mindesthöhe (`38px`) für jederzeit voll lesbare Folge-Anfragen.
