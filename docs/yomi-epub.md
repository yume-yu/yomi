# Yomi の EPUB 形式（エピソードの受け渡し）

Yomi のエピソードを端末の間（Android・iOS・macOS）で受け渡すための形式です。
中身は EPUB 3 のメディアオーバーレイ（文章＋音声＋段落ごとの時刻）なので、
Apple Books などの読書アプリでも、文章を追いながら聞けることを狙っています。

この文書は、Android 版（`Epub.kt`・`Export.kt`・`EpisodeStore.kt`）の実装を書き起こしたものです。
iOS・macOS 版は、ここに書いた形を読み書きできれば、Android 版と受け渡しができます。

- 形式の版: 1（`yomi/episode.json` の `version`）
- 確認の状況（2026-12-02）: Android 版で書き出し → 読み込みの往復は確認済み。
  epubcheck による検査と、Apple Books での再生はまだ確認していない

## 1. エピソードとは

Yomi のエピソードは、次のものの組です。EPUB はこれを丸ごと運びます。

| 項目 | 内容 |
|---|---|
| `id` | エピソードの ID（UUID の文字列）。端末をまたいでも変えない。同じエピソードかどうかはこれで判断する |
| `createdAt` | 作った日時（Unix 時刻のミリ秒） |
| `text` | 元の文章。掛け合いなら行頭の【A】【B】も含む、入力したままの文章 |
| `model` | speech-proxy に頼んだモデル名。空なら既定のモデル |
| `voice` | 声。掛け合いでは A の声 |
| `chunks` | 段落の文章の並び。読み上げ・再生・表示の単位 |
| `chunkVoices` | 段落ごとの声。`chunks` と同じ数。一人語りでは空のこともある（そのときは全段落 `voice`） |
| 段落の音声 | 段落ごとの音声ファイル。`chunks` と 1 対 1 |
| `durationsMs` | 段落ごとの音声の長さ（ミリ秒） |
| `resumeIndex`・`resumePositionMs` | 続きから再生する位置（段落の番号と、その段落の中の位置） |

- **掛け合いかどうか**は、`chunkVoices` に 2 種類以上の声があるかで決まります。
  `text` を読み直して判断する必要はありません。
- **段落の分け方**は、読み込む側でやり直しません。`chunks` をそのまま使います
  （Android 版の分け方は `TextSplitter.kt`。文末で区切り、最初の段落は 40 字、以降は 100 字まで）。
- **タイトル**は保存していません。`chunks` の最初の、空でない段落から作ります
  （行頭の【A】【B】や `A：` を除き、40 字を超えたら切って「…」を付ける）。
  EPUB の中の `title` は、ほかのアプリ向けの表示用です。

## 2. ファイルの構成

```
Yomi_20261127-1012_タイトル.epub   （zip）
├─ mimetype                        "application/epub+zip"（先頭・無圧縮）
├─ META-INF/
│   └─ container.xml               package.opf の場所
└─ OEBPS/
    ├─ package.opf                 目録（メタデータ・ファイル一覧・読む順）
    ├─ nav.xhtml                   目次（EPUB の必須ファイル。1 項目だけ）
    ├─ style.css
    ├─ script.xhtml                台本。段落ごとに <p id="c0"> …
    ├─ script.smil                 段落と音声の対応（メディアオーバーレイ）
    ├─ yomi/
    │   └─ episode.json            Yomi で読み込むための情報
    └─ audio/
        ├─ 0000.opus               段落 0 の音声（Opus のとき）
        ├─ 0001.opus               …
        └─ …                       AAC のときは 0000.m4a …
```

- zip の**最初のエントリ**は `mimetype` で、**圧縮しない（STORED）**こと。中身は改行なしの `application/epub+zip`。
  EPUB の決まりです。ほかのエントリは圧縮してよい（Android 版は DEFLATE）。
- ファイル名は `Yomi_<作成日時 yyyyMMdd-HHmm>_<タイトルの先頭 30 字>.epub`。
  ファイル名に使えない文字と空白は `_` にします。読み込みではファイル名を見ません。
- 文字コードはすべて UTF-8。

## 3. 音声

段落ごとに 1 ファイルです。1 つの EPUB の中では、すべての段落が同じ形式です。

| 形式 | 拡張子 | `media-type` | 中身 |
|---|---|---|---|
| Opus | `.opus` | `audio/opus` | Ogg に入った Opus。speech-proxy から受け取ったファイルそのまま（既定 24kbps・モノラル・48kHz） |
| AAC | `.m4a` | `audio/mp4` | MP4 に入った AAC-LC。48kbps・モノラル・48kHz |

- ファイル名は `audio/%04d.<拡張子>`（段落の番号を 4 桁の 0 埋め）。ただし読み込みでは名前の規則に頼らず、
  `yomi/episode.json` の `audio` に書かれたパスを使います。
- **Opus を選ぶ理由**: 小さく、変換がいらない。Apple の標準の再生機能では、Ogg に入った Opus を再生できない
  可能性があるので、iOS・macOS で使う場合は Opus のデコーダ（libopus・libogg）を組み込む必要がある。
- **AAC を選ぶ理由**: Android・iOS・macOS のすべてに標準のエンコーダとデコーダがある。サイズは Opus の約 2 倍。
- **AAC の頭の無音**: AAC のエンコーダは頭に 1024 サンプルほどの準備の分（約 21〜70ms）を入れます。
  Android 版はこれを切り詰めていないので、段落ごとに少し長くなります。
  `durationsMs` と SMIL の `clipEnd` は、この分を含めた、変換後のファイルの長さです。
- Android 版で AAC を書き出すときは、Opus を PCM に戻してから AAC にエンコードし直します（`Aac.kt`）。
  もとが AAC の段落（AAC の EPUB から読み込んだもの）は、そのまま使います。

## 4. 各ファイルの中身

### 4.1 `META-INF/container.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
```

読み込むときは、ここの `full-path` から `package.opf` の場所を知り、その**ディレクトリを基準**に
`yomi/episode.json` と音声のパスを解決します（Android 版の書き出しでは `OEBPS/`）。

### 4.2 `OEBPS/package.opf`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid" xml:lang="ja">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:26db4c76-0f24-41da-b132-d2d3f53cce78</dc:identifier>
    <dc:title>おはようございます。昨日2026年11月26日のニュースを7本まとめました。</dc:title>
    <dc:language>ja</dc:language>
    <dc:creator>Yomi</dc:creator>
    <dc:date>2026-11-27T01:12:00Z</dc:date>
    <meta property="dcterms:modified">2026-12-02T07:18:00Z</meta>
    <meta property="media:narrator">kanna・girl</meta>
    <meta property="media:duration" refines="#overlay">0:11:50.991</meta>
    <meta property="media:duration">0:11:50.991</meta>
    <meta property="media:active-class">-epub-media-overlay-active</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="script" href="script.xhtml" media-type="application/xhtml+xml" media-overlay="overlay"/>
    <item id="overlay" href="script.smil" media-type="application/smil+xml"/>
    <item id="css" href="style.css" media-type="text/css"/>
    <item id="yomi" href="yomi/episode.json" media-type="application/json"/>
    <item id="a0" href="audio/0000.opus" media-type="audio/opus"/>
    <item id="a1" href="audio/0001.opus" media-type="audio/opus"/>
    <!-- 段落の数だけ a<番号> が続く -->
  </manifest>
  <spine>
    <itemref idref="script"/>
  </spine>
</package>
```

| 要素 | 内容 |
|---|---|
| `dc:identifier` | `urn:uuid:` ＋エピソードの `id` |
| `dc:title` | エピソードのタイトル（1 章の規則で作ったもの） |
| `dc:date` | 作った日時（UTC、ISO 8601 の秒まで） |
| `dcterms:modified` | 書き出した日時（UTC）。EPUB の必須項目 |
| `media:narrator` | 声の名前。掛け合いなら、使った声を出てきた順に「・」でつなぐ |
| `media:duration` | 全体の長さ（`h:mm:ss.fff`）。`#overlay` 向けと全体向けの 2 つ。どちらも `durationsMs` の合計 |
| `media:active-class` | 読み上げ中の段落に付くクラス名。`style.css` でハイライトする |

### 4.3 `OEBPS/script.xhtml`（台本）

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="ja" lang="ja">
<head>
  <meta charset="UTF-8"/>
  <title>（タイトル）</title>
  <link rel="stylesheet" type="text/css" href="style.css"/>
</head>
<body>
<section epub:type="bodymatter chapter">
  <h1>（タイトル）</h1>
  <p id="c0" class="line" data-voice="kanna"><span class="speaker">kanna</span>おはようございます。…</p>
  <p id="c1" class="line" data-voice="kanna"><span class="speaker">kanna</span>米国の14カ国・地域への…</p>
  <p id="c3" class="line" data-voice="girl"><span class="speaker">girl</span>了解。じゃあ、関税からですね。</p>
</section>
</body>
</html>
```

- 段落 1 つにつき `<p id="c<番号>">` 1 つ。番号は 0 から。
- `data-voice` はその段落の声。
- `<span class="speaker">` は**掛け合いのときだけ**付けます（声の名前を小さく出す）。一人語りでは付けません。
- 文章は XML の決まりどおりにエスケープします（`&` `<` `>` `"`）。XML に書けない制御文字
  （U+0000〜U+0008、U+000B、U+000C、U+000E〜U+001F）は落とします。
- **読み込みではこのファイルを使いません。**台本は `yomi/episode.json` の `chunks` から取ります。

### 4.4 `OEBPS/script.smil`（段落と音声の対応）

```xml
<?xml version="1.0" encoding="UTF-8"?>
<smil xmlns="http://www.w3.org/ns/SMIL" xmlns:epub="http://www.idpf.org/2007/ops" version="3.0">
  <body>
  <seq id="seq" epub:textref="script.xhtml" epub:type="bodymatter chapter">
    <par id="p0"><text src="script.xhtml#c0"/><audio src="audio/0000.opus" clipBegin="0s" clipEnd="7.249s"/></par>
    <par id="p1"><text src="script.xhtml#c1"/><audio src="audio/0001.opus" clipBegin="0s" clipEnd="8.800s"/></par>
  </seq>
  </body>
</smil>
```

- 段落 1 つにつき `<par>` 1 つ。`clipBegin` は常に `0s`、`clipEnd` はその段落の `durationsMs` を秒にしたもの
  （小数点以下 3 桁、例: `7.249s`）。
- **読み込みではこのファイルを使いません。**ほかの読書アプリのためのものです。

### 4.5 `OEBPS/nav.xhtml`・`OEBPS/style.css`

`nav.xhtml` は EPUB の必須ファイルで、`script.xhtml` を指す項目が 1 つだけあります。
`style.css` の中身は次のとおりです。

```css
body { line-height: 1.8; }
p.line { margin: 0 0 0.8em; }
.speaker { display: block; font-size: 0.75em; color: #888; }
.-epub-media-overlay-active { background-color: rgba(255, 220, 80, 0.35); }
```

### 4.6 `OEBPS/yomi/episode.json`（Yomi で読み込むための情報）

読み込みで使うのは、このファイルと音声だけです。

```json
{
  "format": "yomi-episode",
  "version": 1,
  "id": "26db4c76-0f24-41da-b132-d2d3f53cce78",
  "createdAt": 1795738320000,
  "title": "おはようございます。昨日2026年11月26日のニュースを7本まとめました。",
  "text": "【A】おはようございます。…\n【B】了解。じゃあ、関税からですね。\n…",
  "model": "",
  "voice": "kanna",
  "chunks": ["おはようございます。…", "米国の14カ国・地域への…", "…"],
  "chunkVoices": ["kanna", "kanna", "…"],
  "durationsMs": [7249, 8800, 3240],
  "audio": ["audio/0000.opus", "audio/0001.opus", "audio/0002.opus"],
  "resumeIndex": 31,
  "resumePositionMs": 1200
}
```

| キー | 型 | 必須 | 内容 |
|---|---|---|---|
| `format` | 文字列 | ○ | 常に `"yomi-episode"` |
| `version` | 数 | ○ | 形式の版。今は `1` |
| `id` | 文字列 | ○ | エピソードの ID |
| `createdAt` | 数 | | 作った日時（Unix 時刻のミリ秒）。無ければ読み込んだ時刻 |
| `title` | 文字列 | | 表示用。読み込みでは使わない（タイトルは `chunks` から作る） |
| `text` | 文字列 | | 元の文章。無い・空なら `chunks` を改行でつないだもの |
| `model` | 文字列 | | speech-proxy のモデル名 |
| `voice` | 文字列 | | 声（掛け合いでは A の声） |
| `chunks` | 文字列の配列 | ○ | 段落の文章。1 つ以上 |
| `chunkVoices` | 文字列の配列 | | 段落ごとの声。空なら全段落 `voice` |
| `durationsMs` | 数の配列 | | 段落ごとの長さ。`chunks` と数が違えば、読み込む側で音声から測る |
| `audio` | 文字列の配列 | ○ | 段落ごとの音声のパス（`package.opf` のあるディレクトリからの相対パス）。`chunks` と同じ数 |
| `resumeIndex` | 数 | | 続きから再生する段落。`0`〜`chunks の数 - 1` に収める |
| `resumePositionMs` | 数 | | その段落の中の位置（ミリ秒） |

- 版を上げるのは、古い Yomi が読むと壊れる変更をしたときだけにします。キーを足すだけなら版は上げません
  （知らないキーは無視すること）。

## 5. 書き出し（Android 版の動き）

- 書き出せるのは、音声がすべてできあがったエピソードだけ。
- 組み合わせは「中身（音声だけ・EPUB）」×「音声（Opus・AAC）」の 4 通り。この文書は EPUB の 2 通りを扱う。
- AAC の段落を含むエピソード（AAC の EPUB から読み込んだもの）は、Opus では書き出せない（Opus への変換はしない）。
- いったんアプリの一時ディレクトリに作り、できあがってから「ダウンロード」に写す。途中で失敗・中止したら何も残さない。
- 書き出し中は、モーダルの進捗ダイアログで操作を止める（AAC は段落の数で進み具合を出す）。
- 目安（Pixel 9a、12 分・85 段落）: EPUB（Opus）は 1 秒ほどで 2.0MB、EPUB（AAC）は約 21 秒で 4.3MB。

## 6. 読み込み（Android 版の動き）

1. zip として開き、`mimetype` が `application/epub+zip` であることを確かめる。
2. `META-INF/container.xml` の `full-path` から `package.opf` の場所を知る。
3. その隣の `yomi/episode.json` を読む。無ければ「Yomi で書き出した EPUB ではありません」として断る
   （ほかのアプリで作った EPUB には、元の文章や声の情報が無いため）。
4. `format` が `yomi-episode` でなければ断る。`version` が知っている版より新しければ、
   「Yomi を更新してください」として断る。
5. `chunks` が空、または `audio` と数が合わなければ断る。
6. **同じ `id` のエピソードがすでにあれば、取り込まずにそれを開く**（上書きしない）。
7. 音声を段落ごとに取り出す。拡張子で形式を決める（`.opus`・`.ogg` → Opus、`.m4a`・`.mp4`・`.aac` → AAC、
   それ以外は断る）。
8. 一時ディレクトリに全部書いてから、エピソードの置き場所に移す（途中で失敗しても半端なエピソードを残さない）。
9. `durationsMs` が無い・数が合わなければ、音声ファイルから長さを測る。
10. 読み込んだエピソードのページを開く。

読み込み中も、モーダルの進捗ダイアログで操作を止めます。

## 7. 読み込んだあとの扱い（Android 版）

- 段落の音声は、Opus なら `N.ogg`、AAC なら `N.m4a` として、エピソードの置き場所に入れる。
  再生はどちらの形式でもそのまま行う。
- 段落を作り直すと（「音声を作り直す」や、段落を長押しして読みを直す）、その段落は speech-proxy から受け取った
  Ogg Opus に置き換わる。そのため、1 つのエピソードの中で Opus と AAC が混ざることがある。
- 続きから再生する位置は、書き出したときのものを引き継ぐ。

## 8. iOS・macOS で実装するときの注意

- **zip**: Foundation に zip を読み書きする公開 API が無いので、ZIPFoundation などを使う。
  書き出しでは、`mimetype` を先頭・無圧縮にできるものを選ぶ。
- **XML**: 読み込みで要るのは `container.xml` だけ（`XMLParser` で足りる）。Android 版は正規表現で `full-path` を取っている。
- **Opus**: AVFoundation は Ogg に入った Opus を再生できない可能性がある（OS の版による。未確認）。
  Opus の EPUB を扱うなら、libopus・libogg を組み込んでデコードするか、読み込むときに AAC に変換する。
  AAC の EPUB だけを扱うなら、標準の機能で足りる。
- **AAC の書き出し**: `AVAudioConverter`（または `AVAssetWriter`）で AAC-LC 48kbps・モノラルにする。
  合成した音声（PCM）から直接作れる。
- **ID**: 新しく作るエピソードの `id` は UUID の文字列にする。端末をまたいで受け渡すときは変えない。
- **長さ**: `durationsMs` はファイルの実際の長さに合わせる（シークバーや「続きから」の計算に使う）。

## 9. 決めていないこと・未確認のこと

- epubcheck による検査と、Apple Books での再生（読み上げに合わせたハイライト）は未確認。
- ほかのアプリで作った EPUB（`yomi/episode.json` が無いもの）の読み込み。
  SMIL と XHTML から組み立てることはできるが、1 本の音声を `clipBegin`・`clipEnd` で区切っている EPUB は、
  段落ごとのファイルに分ける処理が要る。
- ファイルアプリで EPUB を開いたときに Yomi を候補に出すかどうか（Android 版は未対応）。
- 同じ `id` のエピソードがあるときに、上書きや別のエピソードとして取り込む選択肢を出すかどうか。
