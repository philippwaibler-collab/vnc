# VNC Touch – Android-App

Verbindet sich direkt per VNC (ohne Zusatzsoftware) mit:

| Taste in der App | IP-Adresse        | Port | Passwort |
|------------------|-------------------|------|----------|
| Bildschirm 1     | 192.168.100.110   | 5900 | wbbtx    |
| Bildschirm 2     | 192.168.100.104   | 5900 | wbbtx    |

Das Handy muss im selben Netz (WLAN) wie die beiden Geräte sein.

## APK erzeugen

**Variante A – Android Studio (am einfachsten am PC)**
1. Android Studio installieren: https://developer.android.com/studio
2. *File → Open* → diesen Ordner `VncTouch` wählen, warten bis „Gradle sync“ fertig ist.
3. *Build → Build App Bundle(s) / APK(s) → Build APK(s)*.
4. Die Datei `app/build/outputs/apk/debug/app-debug.apk` aufs Handy kopieren und öffnen
   (einmalig „Installation aus unbekannten Quellen“ erlauben).
   Oder Handy per USB anschließen und auf ▶ *Run* klicken.

**Variante B – ohne Installation, über GitHub**
1. Neues (gern privates) Repository auf github.com anlegen und den Inhalt dieses Ordners hochladen
   (inklusive des versteckten Ordners `.github`).
2. Reiter *Actions* → Lauf „APK bauen“ abwarten (ca. 3–5 Minuten).
3. Unten bei *Artifacts* `VncTouch-apk` herunterladen, entpacken, APK aufs Handy, installieren.

## Bedienung

**Obere Leiste:** `Bildschirm 1` / `Bildschirm 2` schaltet um. Beide Verbindungen bleiben offen,
der Wechsel ist also sofort da.

**☝ Touch-Modus** (Standard, ideal für Bedienpanels)
- Antippen = Klick an dieser Stelle
- Finger gedrückt halten = Maustaste bleibt gedrückt (z. B. Tipp-/Jog-Tasten)
- Finger ziehen = Ziehen mit gedrückter Taste
- Zwei Finger spreizen/ziehen = Zoomen und Verschieben
- Kurz mit zwei Fingern tippen = Rechtsklick

**🖱 Maus-Modus** (wie ein Laptop-Touchpad)
- Finger bewegt den Mauszeiger, Tippen = Linksklick
- Doppeltippen und halten = Ziehen, Zwei-Finger-Tipp = Rechtsklick
- Zwei Finger hoch/runter = Mausrad, spreizen = Zoom

**Weitere Tasten:** ⌨ Bildschirmtastatur · Strg / Alt / Win gelten für die nächste Taste ·
Esc, Tab, Pfeile, Entf, Strg+Alt+Entf · *Anpassen* = ganzes Bild zeigen · ⚙ = Einstellungen ·
▴ blendet die Leiste aus (▾ oben rechts holt sie zurück).

**Einstellungen (🔒 Passwort `wbbtx`):** ⚙ antippen oder lange auf eine Bildschirm-Taste drücken.
Dort lassen sich für beide Tasten Bezeichnung, IP-Adresse, Port und VNC-Passwort ändern.
Statt Port 5900 kann auch die Displaynummer eingegeben werden (1 → 5901).
„Standardwerte“ stellt die ursprünglichen Adressen wieder her. Die Standardwerte und das
Einstellungs-Passwort stehen oben in `MainActivity.java`.

Bricht die Verbindung ab, versucht die App es alle 3 Sekunden erneut.

## Voraussetzungen am VNC-Server
- Anmeldung per **VNC-Passwort** (klassische VNC-Authentifizierung). Server, die nur
  Windows-/Systemanmeldung oder verschlüsselte Verbindungen anbieten (z. B. RealVNC im Modus
  „System authentication“), muss man auf „VNC password“ umstellen – die App zeigt dann eine
  entsprechende Meldung.
- Unterstützte Bildkodierungen: ZRLE, Hextile, CopyRect und Raw. Raw beherrscht jeder
  VNC-Server, die App funktioniert also grundsätzlich mit allen; ZRLE/Hextile machen sie schneller.

Hinweis: Das Passwort steht im Klartext in der App. Für Geräte im abgeschotteten
Maschinennetz ist das üblich; die APK sollte trotzdem nicht öffentlich weitergegeben werden.
