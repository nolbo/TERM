# Bundled fonts

Unmodified variable fonts from the official [Google Fonts repository](https://github.com/google/fonts), downloaded on 2026-10-02. Google Sans supports weights 400–700; Google Sans Code supports weights 300–800. Both include upright and italic faces.

Both families are licensed under SIL Open Font License 1.1. License copies ship in the APK assets: [Google Sans](../android-app/src/main/assets/licenses/GoogleSans-OFL.txt) and [Google Sans Code](../android-app/src/main/assets/licenses/GoogleSansCode-OFL.txt).

| App resource | Upstream file | SHA-256 |
| --- | --- | --- |
| `google_sans_regular.ttf` | [GoogleSans[GRAD,opsz,wght].ttf](https://github.com/google/fonts/blob/main/ofl/googlesans/GoogleSans%5BGRAD%2Copsz%2Cwght%5D.ttf) | `d0a87d835a944b8b40d0e82a5651bb59ab97b936a2aeed5946eb57e7b2a3a90a` |
| `google_sans_italic.ttf` | [GoogleSans-Italic[GRAD,opsz,wght].ttf](https://github.com/google/fonts/blob/main/ofl/googlesans/GoogleSans-Italic%5BGRAD%2Copsz%2Cwght%5D.ttf) | `b6662abd2131cad1b248750149a7f2b644f871ebcc9af7fe4cd1135cd290b6d1` |
| `google_sans_code_regular.ttf` | [GoogleSansCode[wght].ttf](https://github.com/google/fonts/blob/main/ofl/googlesanscode/GoogleSansCode%5Bwght%5D.ttf) | `c9649573afcd966f61096b1e9c3c3115e7b54315ca2adf9839c6f8b17d5f8e1f` |
| `google_sans_code_italic.ttf` | [GoogleSansCode-Italic[wght].ttf](https://github.com/google/fonts/blob/main/ofl/googlesanscode/GoogleSansCode-Italic%5Bwght%5D.ttf) | `bdf116292f27aca16e2aefb5534042a25f244d3a9187a521ce97fc2117a4a844` |

The ordinary UI fallback order is Google Sans → Noto Sans KR → Android system fonts. The same ordered native family is exposed to Compose at each weight/style and assigned to the native release-notes TextView. Google Sans Code and terminal custom-font ordering are unchanged.

Korean text uses Noto Sans KR, the Korean edition of Noto Sans CJK (the same design as Android's system Korean font on AOSP), so the UI looks the same on devices whose manufacturer replaces the system Korean font. The unmodified `NotoSansKR[wght].ttf` from the official [Google Fonts repository](https://github.com/google/fonts/tree/main/ofl/notosanskr) (version 2.004) was downloaded on 2026-12-12. It provides a `wght` axis spanning 100–900, all registered by the app, and covers Hangul, kana and the Han characters used in Korean (such as `漢`). Its [OFL license](../android-app/src/main/assets/licenses/NotoSansKR-OFL.txt) ships in the APK. Characters outside it use Android system fonts.

| App resource | Upstream file | SHA-256 |
| --- | --- | --- |
| `noto_sans_kr_variable.ttf` | [NotoSansKR[wght].ttf](https://github.com/google/fonts/blob/main/ofl/notosanskr/NotoSansKR%5Bwght%5D.ttf) | `194018e6b2b293a7964f037b25c0249ce1418bc9ab3c971060a03aa57861e252` |
