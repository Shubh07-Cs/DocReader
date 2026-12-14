# DocReader – Future Features

Planned features that are not built yet. Move an item to "Done" when it ships.

## PDF reader

### Smaller fixes to what exists
- [ ] **Select text across pages** – today a selection stays within one page.
- [ ] **OCR improvements**
  - [ ] Remember OCR text after the file is closed (store it per file and page).
  - [ ] Make OCR text searchable (search currently only finds the PDF's own text).
  - [ ] Option to OCR the whole document (with progress and cancel).
- [x] **Keep screen on** while reading (always on for now; an on/off setting is still to do).

### Nice to have (some competitors have these)
- [ ] **Fill PDF forms and add a signature** (WPS and Adobe have this).
- [ ] **Read aloud** – text-to-speech for the page.
- [ ] **Reflow / text mode** – show the page as plain, resizable text for small screens.
- [ ] **Two pages side by side** in landscape or on tablets.

### Cleanup
- [ ] Remove the old PDF reader (AndroidPdfViewer + PdfBox) once the MuPDF viewer is fully trusted. Saves roughly 10 MB.

## Word reader
- [ ] EMF/WMF pictures (common in old documents; shown as placeholders now).
- [ ] Legacy Hindi fonts like Kruti Dev show wrong letters (they aren't Unicode); convert them to Unicode.
- [ ] Comments and tracked changes.
- [ ] Strict Open XML .docx files.

## PowerPoint reader
- Animations and slide transitions (slides show their final state)
- Playing embedded video and audio (only the poster picture is shown)
- EMF/WMF pictures (common in old decks) show as a "Picture" box
- WordArt effects, 3D, glow, reflection and soft edges are drawn flat
- Built-in table styles other than the common "Medium Style 2" family use that look
- OpenDocument presentations (.odp)
- Editing slides

## Excel / CSV reader
### Next round (small to medium)
- Select a range of cells (drag, or tap row/column headers) and copy it as a table (today: one cell)
- Cell comments/notes: red corner mark, comment shown in the cell bar
- Conditional formatting: colour fills, colour scales, data bars (icon sets later)
- Pictures placed on sheets at their cell position
- Charts drawn on the sheet at their position (today: Charts button)
- Show the formula behind a cell in the cell bar

### Later
- Filter and sort (needs a view-order layer over stored rows)
- OpenDocument spreadsheets (.ods), together with ODT/ODP
- Charts in old .xls files (rare, poorly supported by POI)
- Shapes on sheets
- Recalculating formulas (the values saved in the file are shown)
- Hindi/legacy-encoded CSV other than UTF-8/UTF-16/Windows-1252
- Editing cells

## E-books (EPUB, MOBI, comics)
- Highlights and notes in e-books (today only PDFs keep them)
- Reading position that survives a text-size change exactly (today: nearest page)
- Font choice, line spacing, margins and sepia theme for e-books
- MOBI books don't open yet through MuPDF: needs a dedicated MOBI/PalmDOC reader (decompress the text records, convert the HTML, extract images) or a MOBI→EPUB conversion step
- AZW3/KFX Kindle formats and FB2/XPS file types
- CBR (RAR) comics in the MuPDF viewer (today: the older comic viewer)

## Text, Markdown, RTF, JSON, XML
- Line numbers and turning word wrap off
- Folding JSON/XML sections
- Pictures and tables in RTF

## OpenDocument (ODT, ODS, ODP)
- Password-protected OpenDocument files
- Charts and embedded objects (shown as a box)
- Headers/footers that differ by page style, and tracked changes in ODT
- Bitmap/pattern fills and 3D shapes in ODP

## DjVu
- Not supported yet: needs a native DjVu decoder (djvulibre) compiled into the app

## Done
- E-books: EPUB and CBZ comics open in the MuPDF viewer (contents, search, selection, thumbnails, bookmarks, resume reading, swipe pages by default), text size that re-flows the book
- Text viewer: plain text read from disk in blocks (huge files open instantly), encoding detection, Markdown with tables/strikethrough/task lists, RTF with formatting, JSON re-indented and coloured, XML coloured and re-indented, text size, search, resume position
- OpenDocument: ODT into the paged Word viewer, ODS streamed into the spreadsheet grid (styles, merges, frozen panes), ODP into the slide viewer (shapes, text, pictures, tables, backgrounds, notes)
- Excel/CSV: new native grid (column letters, row numbers, frozen rows and columns, merged cells, fills, borders, fonts, alignment, wrap and overflow, real column widths and row heights, pinch zoom, ### for numbers that don't fit); number/date/currency/percent formats with saved formula results; streaming reader so 100k+ row sheets open with little memory; sheet tabs (hidden sheets left out); cell bar with full value and copy; search across all sheets; charts viewer; .xlsx/.xlsm/.xltx, .xls/.xlt, CSV/TSV with automatic separator and encoding, password-protected files
- PowerPoint: slide-by-slide swipe or scroll view, slide numbers, thumbnails, full-screen Present mode (tap to advance, skips hidden slides), speaker notes, go to slide; themes, masters and layouts, backgrounds (solid, gradient, picture), 60+ shape types, gradients, outlines, arrows, shadows, groups, cropped pictures, tables with styles and merged cells, charts, SmartArt, bullets and numbering, links (web and jump-to-slide); .pptx/.pptm/.ppsx/.potx and old .ppt/.pps/.pot, password-protected files
- Word: charts (column, bar, stacked, line, area, pie, doughnut, scatter) drawn from the file's saved values; SmartArt diagrams drawn from Word's saved layout
- MuPDF viewer: zoom, thumbnails, contents, go-to-page, last page remembered, password PDFs
- Text selection with handles, copy and share
- Tappable links (real links and plain-text web/email addresses)
- Swipe (page-by-page) and scroll modes
- Dark mode (old behaviour) + optional "Dark pages" that keeps photos in colour
- OCR on tap (English and Hindi/Devanagari)
- Word: page view, headers/footers, lists, images, fonts/colours, tables with merged cells, footnotes, text boxes, contents, copy, search, passwords, old .doc / Word 6, templates, disguised RTF/HTML files
