# CandleStream for CloudStream

A CloudStream extension repository with one provider: **CandleStream**
(candlestream.xyz) — movies and TV series.

## Add it in CloudStream

Settings → Extensions → Add repository, then paste:

```
https://raw.githubusercontent.com/mahanoriginal/candlestream-cloudstream/builds/repo.json
```

Then open the CandleStream repository in the app and install the
CandleStream extension.

## How it works

candlestream.xyz is a JS single-page app keyed by TMDB IDs
(`/watch/movie/{id}`, `/watch/tv/{id}/{season}/{episode}`), so the provider
gets search/metadata from Cinemeta (which carries the TMDB id) and plays
through the same embed servers the site offers on its player pages.

Pushing to `main` builds the plugin with GitHub Actions and publishes
`CandleStream.cs3`, `plugins.json` and `repo.json` to the `builds` branch.
