<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" width="112" alt="Icona di Sonara">

# Sonara

**YouTube Music solo audio, senza account, con un motore audio da audiofilo.**

[![Build APK](https://github.com/marco90-cyber/Sonara/actions/workflows/build.yml/badge.svg)](https://github.com/marco90-cyber/Sonara/actions/workflows/build.yml)
[![Ultima versione](https://img.shields.io/github/v/release/marco90-cyber/Sonara?label=ultima%20versione)](https://github.com/marco90-cyber/Sonara/releases/latest)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84)
[![Licenza GPL-3.0](https://img.shields.io/badge/licenza-GPL--3.0-blue)](LICENSE)

### [⬇ Scarica l'APK](https://github.com/marco90-cyber/Sonara/releases/latest)

[Funzioni](#funzioni) · [Installazione](#installazione) · [Come si usa](#come-si-usa) · [Sonara per Windows](#sonara-connect) · [Compilare](#compilare-da-sorgente)

</div>

<!-- Galleria: quando le immagini sono in docs/screenshots (vedi LEGGIMI.md in quella cartella), togli questo commento.
<p align="center">
  <img src="docs/screenshots/1.png" width="200" alt="Home">
  <img src="docs/screenshots/4.png" width="200" alt="Lettore">
  <img src="docs/screenshots/6.png" width="200" alt="Equalizzatore">
  <img src="docs/screenshots/5.png" width="200" alt="Testi sincronizzati">
</p>
<p align="center">
  <img src="docs/screenshots/2.png" width="180" alt="Ricerca">
  <img src="docs/screenshots/3.png" width="180" alt="Playlist">
  <img src="docs/screenshots/7.png" width="180" alt="Libreria">
  <img src="docs/screenshots/8.png" width="180" alt="Importazione">
  <img src="docs/screenshots/9.png" width="180" alt="Impostazioni">
</p>
-->

## In breve

- 🎧 **Si apre e si ascolta**: niente account, niente pubblicità, niente video.
- 🎚️ **Suono curato**: equalizzatore parametrico, AutoEQ per le tue cuffie, uscita USB esclusiva e bit-perfect.
- 🔀 **AutoMix**: i brani si passano il testimone a ritmo, con una Modalità DJ per gli Extended Mix.
- 🎤 **Testi animati** parola per parola, con traduzione e romanizzazione; se mancano, li genera l'AI sul telefono.
- 📥 **Le tue playlist**: importa quelle pubbliche di Spotify, Deezer e YouTube.
- 🚗 **Ovunque**: download offline, Android Auto e comando di Sonara sul PC.

## Funzioni

### Home e scoperta
- **Consigli dai tuoi gusti**: Mix, *Scopri settimanale*, *Novità per te*, artisti simili e scaffali dei generi che ascolti di più. I gusti si calcolano sul telefono da ascolti, salti, mi piace e non mi piace.
- **In evidenza**: le classifiche di Spotify e Deezer in base al Paese scelto.
- **Radio** da un brano e **radio infinita**: quando la coda sta finendo, arrivano brani simili.
- **Generator**: crea una playlist in 9 modi diversi (brani top, recenti, radio, artisti simili, genere, il mio mix, consigli, mai sentiti, la mia libreria).
- **Ricerca** con suggerimenti mentre scrivi e filtri Brani, Artisti, Album e Playlist.
- **Nascondi brani lunghi**: un limite di durata, da 5 a 30 minuti.

### Lettore
- Colori presi dalla copertina, scorri per cambiare brano, trascina in basso per chiudere.
- **Forma d'onda** al posto della barra di avanzamento: si calcola una volta per brano, con il Wi-Fi o anche con i dati mobili.
- **Coda modificabile**: trascina per riordinare, scorri per togliere un brano (con Annulla). Con *Casuale* mostra l'ordine vero.
- **Timer di spegnimento**, coda salvabile come playlist, dissolvenza al cambio brano.
- Informazioni a scelta sotto il titolo: formato, bitrate, canali, uscita, percorso del segnale e altro.
- **VU meter** e **analizzatore** con spettro, spettrogramma, volume percepito in LUFS, livelli, fase e PPM.
- **Senza rete aspetta** e riprende da sola dallo stesso punto; fino a 2 minuti di musica già pronti.
- **Avvio rapido**: il link e l'inizio del brano successivo si preparano in anticipo e la cache su disco (fino a 2 GB) evita di riscaricare i riascolti.
- Qualità dello streaming separata per Wi-Fi e dati mobili.

### AutoMix
Spento all'inizio: si accende in *Impostazioni › Riproduzione*. Il motore viene da [LastWave](https://github.com/Clash-Projects/LastWave-native).

- La fine di un brano si sovrappone all'inizio del successivo, **a ritmo** quando i tempi sono vicini, con lo **scambio dei bassi**.
- **Modalità DJ** per gli Extended Mix: passaggi di 64, 32 o 16 battute, BPM adattati fino al 20% e filtro da console.
- **Passaggi scelti dai brani**: miscela lunga, cambio sul drop, uscita col filtro se le tonalità sono lontane. A BPM vicini si passa sempre a tempo: se insieme a lungo stanno male, restano sotto solo le ultime battute di uno e le prime dell'altro. A BPM lontani il primo arriva alla fine e il secondo comincia dal suo inizio; con la musica da ballo e BPM lontani, ogni tanto, il freno del disco. Niente eco. Nel popup leggi quale e perché.
- BPM riconosciuti con due metodi, uno è quello di [Mixxx](https://github.com/mixxxdj/mixxx), e inizio e fine del brano si controllano a vicenda.
- Riconosce le **parti** del brano (intro, groove, salita, drop, break, finale) col metodo di [Djing](https://github.com/marco90-cyber/Djing) e sceglie dove entrare e uscire provando ogni passaggio battuta per battuta: niente vuoti di cassa, niente voci sovrapposte, niente ritornelli tagliati. Il nuovo brano apre il suo drop, o il suo break, proprio dove finisce il vecchio; se ti sposti a passaggio cominciato ne sceglie un altro al volo. Vale anche senza Modalità DJ, con passaggi corti. Nel popup le vedi colorate.
- **Canzoni**: se i due ritmi non vanno a tempo niente effetti e niente tagli. Il vecchio brano arriva alla fine, il nuovo parte da capo, e un'intro sottovoce va sotto al finale così non restano vuoti.
- Toccando il pulsante nel lettore vedi le forme d'onda dei due brani e, se il passaggio non è a tempo, il motivo.

### Equalizzatore e uscita audio
- **Grafico**, **parametrico** fino a 16 filtri e **AutoEQ** con migliaia di profili di cuffie.
- **Confronto A/B** a pari volume, **annulla** e **ripeti**.
- Preset da importare ed esportare nei formati AutoEQ / Equalizer APO e Poweramp.
- **Un profilo per ogni dispositivo**: altoparlante, cuffie, ogni Bluetooth, ogni DAC e Android Auto. Il cambio è automatico.

<details>
<summary><b>Moduli DSP e uscite Hi-Res</b></summary>

- **DSP**: preamp, toni con frequenza e Q, bassi analogici, aria, chiarezza, stereo e surround, bilanciamento, crossfeed, loudness, volume dinamico, headroom automatico, blocco DC, saturazione morbida, limiter look-ahead e dissolvenze.
- **Uscita adattiva**: bit e kHz scelti in base al DAC o alle casse, con ricampionamento libsoxr.
- **USB esclusiva**: driver diretto al DAC, senza il mixer di Android.
- **Uscita diretta**: AudioTrack DIRECT o AAudio esclusiva sulle uscite del telefono.
- **Bit-perfect**: niente DSP, niente ricampionamento, niente volume software.

AutoMix non si può usare insieme a USB esclusiva, uscita diretta e bit-perfect: attivando l'uno si spengono gli altri.

</details>

### Testi
- Sincronizzati **riga per riga o parola per parola**, con quattro stili: Classico, Flow, Halo e Letter Motion.
- **Traduzione** nella lingua del telefono e **romanizzazione**.
- **Testo con AI**: se non si trova, lo genera Whisper direttamente sul telefono (serve un telefono arm64; il modello pesa circa 60 o 190 MB).
- Fonti: LRCLIB, Apple Music e QQ Music (tramite BetterLyrics), Kugou, Unison, Lyrics.ovh e, in via sperimentale, YouTube.

### Importa da Spotify, Deezer e YouTube
- Incolla il link di una playlist **pubblica** nella barra di ricerca. Quelle di Deezer si trovano anche per nome.
- I brani si abbinano per **titolo, artista e durata**, anche con l'app chiusa.
- Le playlist importate si **aggiornano** con un pulsante o da sole, da ogni 6 ore a ogni settimana.

> [!NOTE]
> Spotify mostra solo i primi 100 brani circa di una playlist pubblica.

### Il brano giusto
- **Cambia sorgente**: se l'audio è sbagliato o parte il videoclip, scegli un'altra versione ascoltandone l'anteprima.
- **Controlla durate**: confronta una playlist con le durate ufficiali e propone le correzioni.
- **Correzione brani** (spenta all'inizio): fa lo stesso da sola, e solo nei casi sicuri.

### Libreria e offline
- Preferiti, playlist tue, salvati, cronologia e riepilogo degli ascolti.
- **Download** in una cartella a scelta, divisi per playlist, album o artista, con modifica di tag e copertina.
- Esportazione delle playlist in **.m3u8**.
- **Copia di riserva** nella cartella dei download: dopo una reinstallazione scegli la stessa cartella e ritrovi tutto.
- **Cambio telefono**: libreria, gusti e impostazioni in un solo file, intero o a scelta.

### Android Auto
Copertina, comandi, ricerca e le tue playlist, album e artisti.

## Sonara Connect

Dal pulsante **Dispositivi** in alto nella Home comandi [**Sonara per Windows**](https://github.com/marco90-cyber/Sonara4windows) sullo stesso Wi-Fi. Si abbina una volta con un codice di 6 cifre, poi puoi:

- comandare il PC dal telefono, cercare e far suonare un brano;
- passare la musica dal telefono al PC e viceversa;
- sincronizzare libreria, playlist e gusti, quando lo decidi tu.

## Installazione

1. Apri dal telefono la pagina dell'[**ultima versione**](https://github.com/marco90-cyber/Sonara/releases/latest).
2. Scarica `Sonara-1.0.N.apk` e aprilo. Android chiede il permesso di installare da questa fonte.
3. Segui il benvenuto: notifiche, cartella dei download, Paese, generi e artisti preferiti.

Serve **Android 8.0 o successivo**. All'avvio Sonara controlla se c'è una versione nuova e la scarica dall'app, con la tua conferma.

## Come si usa

| Voglio… | Faccio così |
|---|---|
| Importare una playlist | Incollo il link nella barra di ricerca |
| Ascoltare offline | Pulsante **Scarica** in una playlist, un album o un artista |
| Salvare una playlist, un album o un artista | Segnalibro accanto a **Riproduci** |
| Correggere un audio sbagliato | Menu ⋮ del brano › **Cambia sorgente** |
| Sistemare il suono delle cuffie | Scheda **EQ** › AutoEQ |
| Mixare i brani | Impostazioni › Riproduzione › **AutoMix** |
| Comandare il PC | **Dispositivi** in alto nella Home |
| Cambiare telefono | Impostazioni › **Esporta e importa** |
| Ripartire da zero | Impostazioni › **Dati e ripristino** |

## Domande frequenti

<details>
<summary><b>Compare «conferma di non essere un bot»</b></summary>

YouTube a volte blocca una rete. Sonara mostra un avviso che apre YouTube per confermare; i token anti-bot li genera da sola.

</details>

<details>
<summary><b>Dove finiscono i miei dati?</b></summary>

Libreria, gusti e cronologia restano sul telefono: Sonara non ha un proprio server. Per funzionare contatta YouTube e, quando servono, le fonti di testi e copertine, Spotify, Deezer, iTunes, Google Traduttore e GitHub.

</details>

<details>
<summary><b>Un brano dura più del normale o è un'altra canzone</b></summary>

Usa **Cambia sorgente** dal menu del brano, oppure accendi **Correggi i brani da soli** nelle Impostazioni.

</details>

## Compilare da sorgente

**Kotlin** e **Jetpack Compose** (Material 3) per l'app, **C++** (JNI, Oboe) per il motore audio.

```bash
git clone https://github.com/marco90-cyber/Sonara.git
cd Sonara
gradle :app:testDebugUnitTest   # test
gradle :app:assembleDebug       # APK di prova
```

Servono JDK 17, Gradle 8.9, Android SDK 35, NDK e CMake. A ogni push su `main` [GitHub Actions](.github/workflows/build.yml) esegue i test, firma l'APK e lo pubblica nelle release; per una release tua serve una tua firma.

<details>
<summary><b>Struttura del codice</b></summary>

I pacchetti sono in `app/src/main/java/com/marco/mlplayer`.

| Cartella | Contenuto |
|---|---|
| `yt/` | YouTube Music, consigli, download, importazione, copia di riserva |
| `audio/` | Motore audio, DSP, profili EQ, uscite dirette, servizi |
| `automix/` | Analisi dei brani e passaggi di AutoMix |
| `connect/` | Sonara Connect |
| `lyrics/`, `ai/` | Fonti dei testi, traduzione e generazione con Whisper |
| `tags/` | Tag e copertine nei file scaricati |
| `ui/` | Schermate in Compose |
| `data/`, `util/`, `feedback/` | Impostazioni e modelli, utilità, vibrazione |

Fuori da lì: `app/src/main/cpp` (DSP e uscite native), `usbaudio/` (driver USB) e `archivio/` (vecchia grafica Hi-Fi, non compilata).

</details>

## Contribuire

Segnalazioni e proposte sono benvenute: apri una [issue](https://github.com/marco90-cyber/Sonara/issues) e allega il log (*Impostazioni › Debug › Esporta log*), oppure scrivi nel gruppo Telegram di MLapps. Chi vuole dare una mano allo sviluppo è il benvenuto.

## Note legali

Sonara non è affiliata né approvata da YouTube, Google, Spotify o Deezer; i nomi appartengono ai rispettivi proprietari. L'app è pensata per uso personale e legge soltanto contenuti pubblici, con interfacce non ufficiali che possono smettere di funzionare. Sei tu a rispettare i termini dei servizi e le leggi sul diritto d'autore del tuo Paese.

## Crediti

[NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor), [Media3](https://github.com/androidx/media), [OkHttp](https://github.com/square/okhttp), [Oboe](https://github.com/google/oboe), [libsoxr](https://sourceforge.net/projects/soxr/), [jaudiotagger](https://github.com/ijabz/jaudiotagger), [Coil](https://github.com/coil-kt/coil), [AutoEQ](https://github.com/jaakkopasanen/AutoEq), [LRCLIB](https://lrclib.net), [BetterLyrics](https://github.com/boidushya/better-lyrics), [LastWave](https://github.com/Clash-Projects/LastWave-native) (AutoMix, uscite audio dirette, stile della Libreria e dei testi, Generator, token anti-bot), [decent-player](usbaudio/LICENSE) (driver USB), [whisper.cpp](https://github.com/ggml-org/whisper.cpp), il [decoder FFmpeg di Jellyfin](https://github.com/jellyfin/jellyfin-androidx-media), [Tryptify](https://github.com/tryptz/Tryptify) e l'Audio EQ Cookbook di Robert Bristow-Johnson. Dettagli e licenze in [NOTICE](NOTICE).

## Licenza

[GPL-3.0](LICENSE)
