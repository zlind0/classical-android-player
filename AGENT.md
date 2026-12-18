# Android iOS 5 typography

- Use the shared `Ios5Sans` family from `ui/ios5/Ios5Theme.kt` for Android iOS 5 interface text. It combines TeX Gyre Heros for Latin and STHeiti (华文黑体) for Chinese. Use `FontWeight.Normal` and `FontWeight.Bold` for the bundled regular and bold faces.
- Apply this to shelf headings, book labels, generated cover titles and authors, folder names, controls, and status text. Check shared shelf components on both Home and Books.
- A new Compose `TextStyle` can bypass the inherited font. Set `fontFamily = Ios5Sans` explicitly in custom styles or copy a style that already uses it.
- Preserve the reader’s own typography settings and original cover artwork.
