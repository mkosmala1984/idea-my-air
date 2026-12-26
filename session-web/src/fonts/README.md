# JetBrains Mono

The code font of the page, version 2.304, SIL Open Font License 1.1 (`public/JetBrainsMono-OFL.txt`, which the build puts
beside the page). Cut down to Latin with its accented letters, arrows, signs and box drawing, without ligatures, so that
code reads as it was written. Made from the release's `fonts/ttf` with fonttools (`pip install fonttools brotli`), for
Regular and for Bold:

```bash
pyftsubset JetBrainsMono-Regular.ttf --flavor=woff2 --layout-features=ccmp,mark,mkmk,locl --output-file=JetBrainsMono-Regular.woff2 \
  --unicodes=U+0020-007E,U+00A0-017F,U+0218-021B,U+02C6-02DD,U+0300-0304,U+0306-030C,U+0326-0328,U+2010-2027,U+202F-203E,U+2044,U+2070-2089,U+20AC,U+2116,U+2122,U+2190-21FF,U+2200-22FF,U+2300-23FF,U+2500-25FF,U+2610-2612,U+2713-2718,U+27E8-27E9,U+FFFD
```
