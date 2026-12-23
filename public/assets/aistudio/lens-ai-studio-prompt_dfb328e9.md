# Prompt: build "Lens Engine Trainer" (native Android)

Build an Android app in Kotlin. Attached: `lens-trainer.html`, the approved UI. Put it in `assets/` and show it full screen in a WebView. Do not redesign it.

## Identity
- Name: Lens Engine Trainer. Tagline: «درّب كيبوردك من كلامك» / "Train your keyboard on your own words".
- Icon: adaptive + monochrome; white lens (circle with handle) with a text caret "^" inside, on a 135° gradient #5B45D6 → #8B3FC9.
- Colours: light bg #F5F4FB, card #FFFFFF, text #1A1830; dark bg #0D0D0D, card #161616, text #EDEDED, accent #A594FF → #CF8CFF.
- System font, Arabic RTL and English LTR, theme follows the system. Tone: short, plain, honest.

## Target
Honor 400, Android 17. No root. No server, no Python: everything on-device. Splash screen and edge-to-edge in the theme colours.

## JavaScript bridge
Expose `@JavascriptInterface` object `Android`:
`uiReady()`, `pickEngine()`, `pickChats()`, `startTraining(dryRun: Boolean)`, `cancelTraining()`, `restoreBackup()`, `exportEngine()`.
Report back with `evaluateJavascript` (JSON-encode all values, call on the main thread):
- `Lens.state({engine, words, pairs, langCount, lastTraining, messages, extracted, duplicates, extractedPairs, newWords, oldWords, newPairs, split, files:[name], engineFiles:[{name,info}], langs:[{name,words,pairs}], history:[{date,result}]})` (send only known keys)
- `Lens.progress(0..100)`, `Lens.done(state)`, `Lens.error(message)`
Persist state and history, and resend them on `uiReady()`.
The processing switches and the haptics switch are visual only: wire them to real settings (add bridge methods as needed).

## Engine and training output (most important; attached: Dictionary.kt)
The user trains on large chat exports (up to 500,000 messages), tests the engine, then merges it into the keyboard by hand. The trainer never touches the keyboard.

`pickEngine()` = the user picks the WHOLE keyboard project as one ZIP (GitHub "Download ZIP"). First step of the app:
- Extract safely into private storage (block zip-slip and zip bombs). This project ZIP has its own limit (1 GB extracted, 20,000 files), not the chat limit.
- Find by name, in any folder: `Dictionary.kt`, `Norm.kt`, `LexReader.kt`, `LexBuilder.kt`, `LexFiles.kt`, `Layouts.kt`, `Offensive.kt`, `Background.kt`, `seed_ar.tsv`, `seed_en.tsv`, and the word list assets that LexFiles opens.
- Show each as found / missing by exact name in Engine Explorer, and let the user add a missing file by itself.
- The app cannot compile or run the uploaded Kotlin. It reads data from the ZIP; prediction and normalization logic for "Try the engine" must be ported into the app when you build it. If you need the source of any file above to port it, ask the user for it by name. State in the UI that this test is a port, not the keyboard itself.
`exportEngine()` = save a ZIP with:
1. `assets/seed_{lang}.tsv`, the format `loadUser()` already reads, TAB separated: `prev, next, count` (3 columns) and `prev2, prev, next, count` (4 columns). Sentence start `prev` = `^`. Merge with the existing seed; never drop its lines.
2. `assets/trained_{lang}.tsv`: `word, count`, top 10,000 per language.
3. `Dictionary.kt`: the user's file patched to load `assets/trained_{lang}.tsv` into a SEPARATE read-only `trained` map (never mixed into `learned`, `MAX_LEARNED`, `trimLearned()`, `save()`, `forget()`, `clearLearned()`, or `learnedWords()`). Show the diff. Change nothing else.

Never embed training data as Kotlin literals (compiler and JVM size limits).

Keep the keyboard light: per language TOTAL caps of at most 30,000 bigrams and 20,000 trigrams (existing `seed_{lang}.tsv` lines preserved and subtracted from the cap), minimum count 3 (trained words: top 10,000, min count 5, scaled 2..4). Skip words longer than 40 chars or containing digits or control characters, and drop links, emails and phone numbers.

## Testing screen
Add "جرّب المحرك" / "Try the engine": a text box that shows next-word suggestions from the trained data, plus Before / After on 5% of messages held out from training (how often the real next word was in the top 3). Report real numbers only.

## Import and processing
ZIP, TXT, JSON (several chat layouts, extensible parsers). Maximum 200 files and 100 MB total, counted after extraction; block zip-slip and zip bombs. Detect encodings, strip names/timestamps, keep Arabic diacritics, remove duplicates, detect language, count words and word pairs. Must handle 500,000 messages: stream parse, aggregate counts in SQLite or in batches (no OOM), resumable, off the main thread, with a foreground notification and real progress.

## Order
1) Inspect engine and report. 2) Import and processing. 3) Training, backup, export. Add unit tests and test each step before the next.
