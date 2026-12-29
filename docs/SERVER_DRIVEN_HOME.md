# Server-driven home

Home in YouTube's own order when Settings > Content > "YouTube layout on Home" is on
(`server_home_enabled`, default off). YouTube decides sections/chips/order; Flow renders
known kinds and skips unknown renderers. Any failure with nothing cached falls back to
the usual feed.

- Model/parser: `innertube/pages/home/ServerLayout.kt`, `ServerLayoutParser.kt`
  (reuses `toFeedItem`/`toFeedShelf`, dedupes, stable section ids, continuation, chips)
- Fetch/cache: `data/home/ServerHomeRepository.kt`, `data/cache/CacheManager.kt`,
  `YouTube.serverHomeJson` (FEwhat_to_watch / FEmusic_home, cache-first)
- UI: `ui/screens/home/server/ServerHomeViewModel.kt` (Loading/Server/Fallback/Error,
  refresh, load-more, chip feeds), `ServerHomeSections.kt`, wired in `HomeScreen.kt`
