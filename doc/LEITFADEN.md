# New Pipe KI – Leitfaden

Stand: 29. Dezember 2026

## Kurz gesagt

New Pipe KI ist eine freie YouTube-App für Android, die sich selbst darum kümmert, dass Videos weiter laden und abspielen, wenn YouTube etwas ändert. Sie ist ein inoffizieller Ableger (Fork) von NewPipe 0.29.3 und hat mit dem NewPipe-Team nichts zu tun.

Die App kennt mehrere Wege, YouTube nach einem Video zu fragen. Sie schreibt mit, welcher Weg wie gut geht, benotet die Wege selbst und nimmt den besten zuerst. Das läuft ganz am Handy, ohne Server und ohne Kosten.

Wer will, trägt zusätzlich einen eigenen Claude-Schlüssel ein. Dann darf eine KI bei Problemen die Zahlen ansehen und neue Wege vorschlagen, mit einem festen Monatslimit.

Der Quelltext liegt offen auf GitHub: [App](https://github.com/hallko1234/NewPipe/tree/kipipe) und [Extractor](https://github.com/hallko1234/NewPipeExtractor/tree/kipipe).

## Die Vorteile

Der wichtigste Vorteil: Die App hängt nicht an einem einzigen Zugang zu YouTube. Fällt ein Weg aus, nimmt sie den nächsten, und sie merkt sich, was funktioniert.

| Vorteil | Was das heißt |
| --- | --- |
| Videos laufen weiter, wenn YouTube etwas ändert | Mehrere Wege sind eingebaut. Lädt ein Video über einen Weg nicht, versucht die App sofort den nächsten. Bricht die Wiedergabe ab, holt sie das Video über einen anderen Weg neu und spielt an derselben Stelle weiter. |
| Die App wird mit der Zeit besser | Jeder Versuch wird benotet: lädt es, spielt es, wie schnell, wie gut. Der beste Weg rückt nach vorne, getrennt für WLAN und Mobilnetz. |
| Kein Server, keine Anmeldung, keine Kosten | Lernen und Benoten laufen am Handy. Es gibt kein Konto und keinen Dienst im Hintergrund. |
| Deine Daten bleiben bei dir | Ohne KI spricht die App nur mit YouTube. Mit KI gehen nur Zahlen hinaus, nie Videos, Titel, Suchen oder Verlauf. |
| KI nur, wenn du willst, und mit Kostenbremse | Die KI ist ab Werk aus. Du stellst ein Monatslimit ein, und die App prüft vor jeder Anfrage, ob es reicht. |
| Die KI kann nichts kaputt machen | Sie darf nur Werte zurückgeben, keinen Programmcode. Jeder Wert wird gegen feste Regeln geprüft. Läuft es danach schlechter, nimmt die App die Änderung von selbst zurück. |
| Reparatur direkt am Gerät | Im Wartungsmodus testet die KI die Videos, die nicht gehen, an deinem Handy und stellt die Wege danach ein. |
| Bequemer bedienen | Knöpfe zum Springen zwischen Kapiteln, einstellbare Schriftgröße und Größe der Bedienelemente, YouTube-Links öffnen direkt in der App. |
| Alles von NewPipe bleibt | Keine Werbung, kein Google-Konto nötig, Wiedergabe im Hintergrund, Herunterladen, Abos am Gerät. |
| Offen und nachprüfbar | Der Quelltext ist öffentlich (GPL 3). Ein Knopf in der App zeigt genau, was an die KI gesendet würde. |

Ein Beispiel aus dem Test auf einem Handy: An einem Tag wurden 163 Videos geöffnet. 148 luden gleich über den ersten Weg, die übrigen 15 über einen Ausweichweg, und kein einziges blieb ungeladen.

## Was die App macht

Bei jedem Video läuft dieselbe Kette ab, ohne dass du etwas tun musst.

1. **Fragen.** Die App fragt YouTube über den Weg, der gerade die beste Note hat. Ein Weg ist eine Art, sich bei YouTube als bestimmtes Gerät zu melden. Der Hauptweg ist derselbe wie im normalen NewPipe.
2. **Ausweichen.** Kommt nichts Brauchbares zurück, nimmt sie den nächsten Weg, bis zu vier hintereinander. Für altersbeschränkte Videos gibt es eigene Sonderwege, die nur dann drankommen.
3. **Mitschreiben.** Jeder Versuch kommt in eine Mitschrift am Gerät: welcher Weg, wie lange, geladen oder nicht, welche Fehlerart. Videos stehen darin nur als unkenntliche Kennung. Die Mitschrift behält die letzten 3000 Einträge.
4. **Abspielen prüfen.** Ein Weg gilt erst als gut, wenn das Video eine Minute gelaufen ist oder zu Ende war. Bricht es vorher ab, zählt das gegen den Weg.
5. **Benoten.** Sobald du die App verlässt, rechnet sie die Noten neu. Erfolg zählt am meisten, dann Tempo, dann Bildqualität. Neue Versuche zählen stärker als alte.
6. **Neu reihen.** Der beste Weg kommt nach vorne, getrennt nach WLAN und Mobilnetz. Der eingebaute Hauptweg bleibt immer in der Kette, als Sicherheitsnetz.
7. **Vergleichen.** Wege, die noch kaum bekannt sind, probiert die App ab und zu nebenbei aus, ohne dass dein Video davon abhängt. So bekommen sie eine Note, bevor sie gebraucht werden.

Mit eingerichteter KI kommt ein Schritt dazu: Läuft es schlecht, sieht sich die KI die Zahlen an und übergibt neue Werte, zum Beispiel einen neuen Weg oder das Abschalten eines kaputten. Die App prüft jeden Wert, probiert neue Wege erst nur zum Vergleich aus und nimmt alles zurück, wenn es danach schlechter läuft.

## Installieren und erste Schritte

Nach dem Installieren ist nichts einzustellen: Die App lernt von selbst, die KI bleibt aus, bis du sie einrichtest.

1. Die App-Datei (APK) am Handy öffnen und „Installieren“ wählen. Android fragt beim ersten Mal, ob Apps aus dieser Quelle erlaubt sind.
2. Die App hat eine eigene Kennung. Sie installiert sich neben NewPipe und fasst dessen Daten nicht an.
3. Beim ersten Start fragt die App (ab Android 12), ob YouTube-Links direkt in ihr aufgehen sollen. Mit „Einstellungen öffnen“ kommst du zum richtigen Bild: „Unterstützte Links öffnen“ einschalten, dann „Link hinzufügen“ und alle YouTube-Adressen anhaken.
4. Videos ansehen wie gewohnt. Nach den ersten Videos stehen im Menü „Lab“ die ersten Noten.

Abos und Wiedergabelisten aus NewPipe lassen sich wie dort üblich übernehmen: in NewPipe unter Einstellungen exportieren, hier importieren.

## Einstellen

Alles zum Lernen und zur KI steht in einem einzigen Fenster: seitliches Menü öffnen (drei Striche links oben) und unten auf „Lab: Fehler melden“ tippen. Das Fenster heißt „Lab“.

Oben im Fenster steht der Stand: die Reihenfolge der Wege, ihre Noten mit der Zahl der Versuche, die Größe der Mitschrift, ob die KI bereit ist und was sie diesen Monat gekostet hat.

| Einstellung | Wo | Was sie bewirkt | Ab Werk |
| --- | --- | --- | --- |
| Andere Wege ab und zu zum Vergleich ausprobieren | Lab, Abschnitt „Selbstlernen“ | Die App fragt nebenbei auch andere Wege, damit sie eine Note bekommen. Kostet etwas Datenvolumen. Aus: Die App lernt nur noch aus Ausweichversuchen. | an |
| Claude-Schlüssel | Lab, Abschnitt „KI“ | Schaltet die KI frei, siehe nächster Abschnitt. | leer |
| KI-Modell | Lab, Auswahlliste | Welches Claude-Modell auswertet. Bestimmt Gründlichkeit und Preis. | Opus 5.6 |
| Monatslimit | Lab, Schieberegler | Höchstbetrag im Monat, 0 bis 20 Dollar in Schritten von 50 Cent. 0 heißt: KI aus. | 0 |
| Bei Problemen von selbst auswerten | Lab, Häkchen | Die KI läuft von selbst, wenn es schlecht läuft, höchstens einmal am Tag. Aus: nur auf Knopfdruck. | an |
| Schriftgröße (Prozent) | Einstellungen → Aussehen | 80 bis 160 Prozent, für die ganze App. Wirkt auf neu geöffnete Bildschirme. | 100 |
| Größe der Bedienelemente (Prozent) | Einstellungen → Aussehen | 80 bis 180 Prozent für Knöpfe und Zeitleiste im Player. Wirkt beim nächsten Video. | 100 |

Änderungen im Fenster „Lab“ gelten erst nach „Speichern“. Die Knöpfe im Fenster speichern vorher von selbst.

Im Player gibt es zwei zusätzliche Knöpfe zum Springen an den Anfang des vorigen oder nächsten Kapitels. Der Name des Kapitels wird dabei kurz eingeblendet. Sie erscheinen nur bei Videos mit Kapiteln.

## Claude-Schlüssel eintragen

Der Schlüssel ist freiwillig: Ohne ihn lernt die App genauso, nur ohne KI. Mit ihm rechnet Anthropic die KI-Nutzung über dein eigenes Konto ab.

**Schlüssel besorgen**

1. In der [Claude Console](https://platform.claude.com/) ein Konto anlegen oder anmelden.
2. Guthaben kaufen. Die Claude-API hat kein Gratis-Kontingent; der kleinste Kauf sind 5 Dollar, auf der Seite [Billing](https://platform.claude.com/spending/billing) ([Quelle](https://platform.claude.com/docs/en/about-claude/pricing)).
3. In der Console unter „API Keys“ einen neuen Schlüssel anlegen und kopieren. Er beginnt mit `sk-ant-`. Die Menünamen in der Console können sich ändern.

**In der App eintragen**

1. Seitliches Menü → „Lab: Fehler melden“.
2. Im Abschnitt „KI mit eigenem Claude-Schlüssel“ in das Feld „Schlüssel einfügen (sk-ant-…)“ tippen und den Schlüssel einfügen.
3. Darunter das Modell wählen. Opus 5.6 ist voreingestellt.
4. Den Schieberegler „Monatslimit“ auf einen Betrag über 0 stellen. Empfehlung: mindestens 1 Dollar, siehe Abschnitt Kosten.
5. Auf „Speichern“ tippen.
6. Das Fenster noch einmal öffnen. Im Feld steht jetzt „gespeichert – leer lassen zum Behalten“, und oben steht „KI: bereit“.

Zum Ausprobieren: „Jetzt mit KI auswerten“ antippen. Nach kurzer Zeit erscheint ein Bericht in ein paar Sätzen: was auffällt, was geändert wurde und was offen bleibt.

**So ist der Schlüssel geschützt**

- Er wird verschlüsselt abgelegt, mit einem Schlüssel aus dem Schlüsselspeicher des Geräts. Dafür braucht es Android 6 oder neuer.
- Er steht nicht in den Einstellungen, die NewPipe exportiert, und wird nirgends mitgeschrieben.
- Er geht nur an eine Adresse: `api.anthropic.com`.
- „Schlüssel von diesem Gerät löschen“ entfernt ihn wieder. Hat jemand anderes den Schlüssel gesehen, in der Console sperren und einen neuen anlegen.

## Kosten und Monatslimit

Eine Auswertung kostet mit dem voreingestellten Modell rund 7 Cent, und die App kann das Monatslimit nicht überschreiten. Lernen ohne KI kostet nichts.

| Modell | Preis je Million Token, Eingabe / Ausgabe | Eine Auswertung | Reserve, die frei sein muss |
| --- | --- | --- | --- |
| Opus 5.6 (voreingestellt) | 4 $ / 20 $ | 0,065 $ (gemessen) | rund 0,21 $ |
| Sonnet 5.6 | 2 $ / 10 $ | rund 0,03 $ (gerechnet) | rund 0,11 $ |
| Haiku 5.5 | 0,10 $ / 0,50 $ | unter 0,01 $ (gerechnet) | unter 0,01 $ |
| Fable 5.2 | 8 $ / 40 $ | rund 0,13 $ (gerechnet) | rund 0,42 $ |

Preise laut [Preisseite von Anthropic](https://platform.claude.com/docs/en/about-claude/pricing), Stand 29.12.2026. Die gemessene Auswertung hatte 9.613 Token Eingabe und 1.304 Token Ausgabe; die anderen Zeilen sind dieselbe Anfrage zu den Preisen des Modells.

**So hält die App das Limit**

- Vor jeder Anfrage rechnet sie mit dem teuersten Fall: lange Eingabe und die längste erlaubte Antwort. Passt das nicht mehr ins Limit, fragt sie gar nicht erst. Das ist die „Reserve“ in der Tabelle.
- Darum sollte das Limit deutlich über der Reserve liegen. Mit 1 Dollar gehen bei Opus 5.6 etwa zwölf Auswertungen im Monat.
- Nach jeder Antwort schreibt die App die wirklichen Kosten auf und zeigt die Summe des Monats im Fenster „Lab“. Die verbindliche Abrechnung steht in der Claude Console.

**Wann die KI von selbst läuft**

Nur wenn in den letzten 24 Stunden eines davon zutrifft, und höchstens einmal am Tag:

- mindestens 10 Videos geöffnet und eines davon über keinen Weg geladen
- mindestens 10 Videos geöffnet und weniger als 85 Prozent gleich über den ersten Weg geladen
- mindestens 8 Wiedergaben und mehr als 15 Prozent davon mit Fehler

Nach jeder zweiten selbst gestarteten Auswertung macht sie drei Tage Pause, damit ein Problem, das sie nicht lösen kann, nicht jeden Tag Geld kostet.

Der Wartungsmodus kostet mehr als eine Auswertung, weil er bis zu zehn Runden läuft. Gemessen ist das noch nicht.

## Wartungsmodus

Im Wartungsmodus untersucht die KI Abspielfehler direkt an deinem Handy, statt nur Zahlen anzusehen. Er braucht einen gespeicherten Schlüssel und ein Monatslimit über 0.

**Start:** Gibt es innerhalb von fünf Minuten zwei Abspielfehler, fragt die App von selbst, ob die KI das untersuchen soll. Von Hand geht es im Fenster „Lab“ über „Wartungsmodus (KI testet an diesem Handy)“.

**Ablauf:**

1. Die App schickt der KI die Fakten zu den Fehlern: Weg, Fehlerart, Stelle im Video, wie viel schon geladen war. Die Videos heißen dabei nur V1, V2.
2. Die KI bestellt kleine Tests. Das Handy führt sie im Hintergrund aus und meldet die Ergebnisse zurück.
3. Das wiederholt sich bis zu zehn Runden lang, höchstens 20 Minuten. Die App bleibt dabei normal benutzbar.
4. Am Ende kommt ein Bericht in ein paar Sätzen. Hat die KI eine Lösung gefunden, übergibt sie Werte, die wie immer geprüft werden.

**Was das Handy für die KI tun kann, und sonst nichts:**

- ein Video über einen bestimmten Weg holen und melden, was zurückkam
- an bestimmten Stellen eines Videos ein kleines Stück anfragen, um zu prüfen, ob Vorspulen geht
- bis zu 70 Sekunden warten, um zu prüfen, ob eine Adresse später abgewiesen wird
- Modul, Netzart und Reihenfolge der Wege nennen

Der Wartungsmodus braucht etwas Datenvolumen und kostet KI-Guthaben.

## Was das Gerät verlässt

Ohne KI spricht die App nur mit YouTube und den anderen Diensten, die du in ihr selbst nutzt. Es gibt keinen Server des Herstellers und keine Auswertung im Hintergrund.

| Wann | Wohin | Was hinausgeht |
| --- | --- | --- |
| Immer, beim Ansehen | YouTube | Die Anfragen für Videos, wie bei NewPipe. |
| Auswertung durch die KI | api.anthropic.com, über deinen Schlüssel | Zahlen je Weg (Versuche, Erfolge, Dauer, Fehlerarten), Netzart (WLAN oder mobil), die Liste der Wege, frühere Notizen der KI. |
| Auswertung durch die KI | raw.githubusercontent.com | Nichts. Die App holt nur eine öffentliche Liste bekannter Zugänge ab, damit die KI aktuelle Werte kennt. |
| Wartungsmodus | api.anthropic.com, über deinen Schlüssel | Zusätzlich die Fakten zu den Fehlern und die Testergebnisse. Videos heißen nur V1, V2. |

**Nie hinaus gehen:** welche Videos du siehst, Titel, Suchen, Abos, Verlauf und eine Kennung deines Geräts.

Dafür sorgt die App an drei Stellen:

- In der Mitschrift stehen Videos von Anfang an nur als unkenntliche Kennung.
- Aus jedem Text, der an die KI geht, werden Internet-Adressen, alles, was wie eine Video-Kennung aussieht, und Netzadressen entfernt.
- Im Wartungsmodus setzt das Handy die echten Videos erst bei sich ein. Die KI sieht nur die Platzhalter.

Geprüft wurde das mit einer echten Mitschrift: In der Zusammenfassung aus 2.489 Einträgen stand keine der 172 Video-Kennungen und keine Gerätekennung.

Selbst nachsehen kannst du es mit dem Knopf „Was geht dabei hinaus?“ im Fenster „Lab“. Er zeigt wörtlich, was eine Auswertung jetzt senden würde.

Was bei Anthropic ankommt, fällt unter die Bedingungen deines Kontos dort. Und wie bei NewPipe kann Android die App-Daten in dein eigenes Geräte-Backup aufnehmen, wenn du das eingeschaltet hast.

## Stand und Grenzen

New Pipe KI ist ein Versuch im Stand von Build 9 und noch keine fertige, für alle freigegebene App. Veröffentlicht ist bisher nur der Quelltext.

- **Noch nicht am Gerät erprobt:** das Fenster „Lab“, das Eintragen des Schlüssels und der KI-Aufruf vom Handy. Die Rechnung dahinter ist geprüft: Die Noten stimmen mit einer zweiten, unabhängigen Rechnung überein, zehn bösartige KI-Antworten wurden abgelehnt, und eine echte KI-Auswertung lief sauber durch.
- **Name und Icon:** An vielen Stellen der App steht noch „NewPipe“, und das Icon ist noch das von NewPipe. Das wird vor der ersten öffentlichen App-Datei ersetzt.
- **Kein Support von NewPipe:** Fehler dieser App bitte nicht beim NewPipe-Team melden.
- **Sprache:** Die Texte des Lab-Teils gibt es nur auf Deutsch.
- **Drehen des Handys:** Nach dem Drehen kann es einige Sekunden dauern, bis das Bild wieder läuft. Der Ton läuft weiter. Eine Lösung ist in Arbeit.
- **Altersbeschränkte Videos:** gehen meist nicht, auch nicht über die Sonderwege.
- **Kein YouTube-Konto:** keine Anmeldung, also auch keine persönlichen Empfehlungen von YouTube.
- **Die KI kann sich irren:** Dafür gibt es die Prüfung der Werte und das selbsttätige Zurücknehmen. Das Zurücknehmen urteilt erst, wenn seit der Änderung mindestens 12 Videos geöffnet wurden. Von Hand geht es jederzeit mit „Letzte Änderung der KI zurücknehmen“.
- **Preise:** Die Preise der Modelle sind fest in der App hinterlegt. Ändert Anthropic sie, stimmt die Kostenanzeige der App nicht mehr genau. Maßgeblich ist die Abrechnung in der Claude Console.
- **Aktualisieren:** Die App meldet keine neuen Fassungen. Neue Fassungen werden von Hand installiert.
