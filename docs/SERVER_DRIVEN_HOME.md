# Server-driven home (best version)
Previous Hark files adapted to real APIs: FeedItem/FeedShelf (innertube.pages.renderer),
toFeedItem/toFeedShelf/distinctKey (FeedItemParsers/ShelfParser), existing FeedShelfSections renderer.
No invented CacheManager/InnerTube.browse/FeedItem fields. Repository fetch is injected
(AccountFeedRepository/InnerTube caller owns client/auth). Advice applied: Unknown fallback,
never throw, dedupe, stable ids, single-flight, cache-first, fallback to legacy HomeScreen.
Wiring (next, deliberate): in FlowApp/HomeScreen, wrap legacy home with ServerHomeScreen,
content = FeedShelfSections(sections=it, ...existing args...), fallback = legacy HomeScreen.
Compile not verified per instruction (no compiling waste).
