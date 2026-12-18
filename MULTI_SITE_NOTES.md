# Multi-site local implementation notes

Base: upstream pgs666/Han1meViewer-iOS main 40d6e70bc8596491938648c64bce3dd7d7fd1864,
downloaded as tarball into this directory. Text edits only; no repo scripts,
builds, or tests were run locally. Push waits for GitHub rate-limit recovery.

## Sites
- Hanime1: original repositories unchanged. Domains hanime1.me/.com,
  hanimeone.me only.
- JavChu (javchu.com): independent site split out of Hanime1's domain
  options. Same Hanime-family repositories/parsers and genre_av AV
  catalog, own identity: section order keys home_section_order.javchu,
  local favorites/history/search/downloads namespaced "javchu", login
  cookies per javchu.com domain, share/web/CF URLs on javchu.com.
  字幕语言/备用媒体 CDN shown (Hanime-family engine). Migration: an
  install on Hanime1 with javchu.com selected lands on JavChu; local
  favorites/history/download rows whose cover/remote URL host is
  javchu.com move to the javchu namespace, indistinguishable rows stay
  under Hanime1. Never a fallback target for Hanime1 or vice versa.
- Pornhub (cn.pornhub.com): 101 categories, 6 sorts, multi-quality HLS,
  guest comments. Account actions not implemented.



- Tangxin (tangxinvlog.pro): search-index.json full catalog (1755 items,
  196 tags, 91 bloggers), no login/comments, playback needs Referer
  (player already sends the current site home URL as Referer).
- 123AV (123av.com / 123av.me / njav.tv): guest browse/search/play, no
  comments, account is web-popup only (not wired, loginPath nil), CF
  challenge possible. Categories from shipped source (9 lists + 16
  genres); detail embed resolves via `<embed origin>/stream?id=` to HLS.
  Direct cloud fetch was policy-blocked; structure cross-checked from the
  shipped 123AV source + third-party records, needs on-device check.
- RouVideo 肉视频 (rou.video only; rn252.xyz is the cover CDN, not a
  mirror): no login/comments, CF possible, age gate seen by crawlers.
  Lists /home, /v sorts (createdAt/likeCount/viewCount), 12 tags, plus
  AI短剧 series area (/series, /s/<id> episodes). Playback /api/hls/<id>
  single-quality AES-128 HLS; HLSDownloader.isHLS recognizes /api/hls/.
  Direct cloud fetch was policy-blocked; needs on-device check.
- Home hero/banner: original is a single HomeBanner (model + parser +
  Swift view all single, no carousel). Pornhub/Tangxin fill it with one
  item; other sites leave it null. Not a multi-card slider upstream.

## Cloudflare
All sites share the original flow: shared HttpClient detects challenge
responses and throws CloudflareBlocked; Swift presents the WebView
verification sheet; cf_clearance is imported into the per-domain cookie
store; CloudflareRetryCenter retries the original request. Request UA is
the same mobile Safari UA as the WebView (no desktop UA hardcoding).
Hanime1/123AV/RouVideo may need verification; Pornhub/Tangxin normally
do not.

## Isolation
- Cookies stored per domain; login/logout only affects the current site.
- Watch history, search history, and downloads are namespaced per site.
- Domain and custom-mirror settings are stored per site.
- Site switching rebuilds the environment and view tree in place
  (no app restart); favorites/history/settings refresh for the new site,
  global theme/player settings are unchanged.

## Known gaps
- Not compiled yet; first cloud build will surface syntax/API errors.
- Search tab is keyword-only on every site (no filter button/panel).
  SiteContentRepository.catalog() still backs home-section title
  resolution and 首页栏目排序. Home appends every non-rail category as an entry-only
  section, rendered as a 全部分类 grid (Pornhub all 101 categories).
  首页栏目排序 lists each site's real home sections; the default order
  is scraped from the site's own homepage link order (Hanime1 from its
  parsed home snapshot, Tangxin from its index), cached 10 minutes,
  with the built-in tables as fallback when scraping fails or matches
  too few sections. Order/hidden are stored per site; Hanime1 keeps
  legacy keys/comma format.
- Pornhub title auto-translation is not wired (cn titles are mostly
  Chinese already); chineseTitle is null.
- Feature set slimmed uniformly: login is the only online account
  function. Favorites are local per site; following tab, watch-later,
  playlists, online history, artist subscribe and comment posting are
  removed from the UI on all six sites (shared-layer account code is
  dormant). Mine page: account, local favorites, local history,
  downloads, settings. Detail share/web URLs are per-site detail URLs.
- PHViewer fork files were not fetched (GitHub rate limit); Pornhub parsing
  was rebuilt from the existing plugin source and live checks.
- Audit round (detail/share/download/comments/settings): share/web/CF
  URLs are per-site detail URLs (PH view_video.php?viewkey, Tangxin
  /videos/, 123AV /en/v/, Rou /v/ or /s/); the guessed /download
  fallback is gone (no source = message).
  Detail tags carry their site list route (123AV genres|tags/…,
  Pornhub href incl. /video?c=) and open that list; keyword search is
  only the no-route
  fallback. Comment replies are read-only like the main list; sites
  without comments show no 评论 segment/tab or sort picker. Download
  menu: case-insensitive quality dedup preferring MP4, auto only when
  sole source, single-source sites download directly, episode lists
  titled 选择下载剧集； file names are site-namespaced + sanitized
  (legacy names still resolve). Pornhub fetchText checks status/empty
  body. Mine → 播放 (same level as 外观） holds
  the full playback section moved out of Settings (13 controls, same
  preference keys/defaults); Settings no longer duplicates it.
  字幕语言/备用媒体 CDN stay Hanime1-only; 默认画质 is a cap (highest
  tier at/below, else closest above, single/non-tier source as-is).
- Mine → 高级 (same level as 外观/播放） holds the advanced sections
  moved verbatim out of Settings: 本地数据 (clear search history /
  local watch history), 缓存 (clear with size), 诊断日志 (toggle, size,
  export/share, clear), 崩溃报告 (last-crash summary when present).
  Same clearing scope, storage keys and defaults; Settings keeps
  界面/下载/网络（站点·域名·镜像·备用CDN)/应用 only.

- Site removal (2026-12-18): 91Porn, Jable and MissAV removed entirely
  (registry, domains, login, comments, capabilities, share URLs); their
  three repository files are empty stubs because snapshot push cannot
  delete files. JavChu was then split out of Hanime1's domain options
  into its own site (see JavChu above). Final six sites: Hanime1,
  JavChu, Pornhub, Tangxin, 123AV, RouVideo. A stored current
  site pointing at a removed site falls back to Hanime1; removed sites'
  local data is left as orphans, not actively cleared.
- Fork-base leftovers (2026-12-18): remote tree diff vs local found 6
  files only on the remote (inherited from the fork main base, snapshot
  pushes cannot delete). Five stubbed empty in b7abb33:
  parser/PornhubHtmlParser.kt (old `banner =` broke the f2cd65a build),
  repository/PornhubSession.kt, parser/PornhubHtmlParserTest.kt,
  iosApp/Core/UI/TitleTranslation.swift, scripts/generate_app_icon.sh.
  References existed only among the leftovers themselves. The sixth,
  Assets.xcassets/AccentColor.colorset (orange), was kept: stubbing a
  colorset Contents.json risks actool failure, and it does not break
  compilation; it does tint Color.accentColor orange.
- SearchParams fix (2026-12-18, ca9643e): artist-route search passed
  SearchParams(genre = route) without the required keyword; now passes
  keyword = "". Preflight scan (constructor calls, removed sites/features,
  SiteId/AppSite switches, brace balance, duplicate types) found no other
  compile-blocking residue; not yet compiled.
- Compile fixes (2026-12-18, e8a731a): Pornhub title fallback chain
  made null-safe (`?.substringBeforeLast(...)?.trim()?.takeIf`);
  RouVideo series episodes Sequence materialized with `.toList()`
  (isEmpty/mapIndexed/sources need List). Scans: other findAll chains
  already end in toList/terminal ops; remaining `?.x().y` hits are
  nullable `orEmpty()` extensions, valid. Not yet compiled.
- Seventh site 爱电影 (2026-12-18, local only, not pushed yet):
  AiDianYingSiteRepository + pure-Kotlin MD5/SHA1 signing
  (AiDianYingCrypto). API www.2bwmv4.com/api/mw-movie with automatic
  base rotation across www/m/ivdy.com; 106 categories （推荐/最新/五频道
  类型+剧情/五榜单/体育直播）, type/plot rebuilt from filer/list with
  built-in fallback, home-module order from the home payload keys.
  Quality: episode/url returns all tiers, never filtered by login,
  resolution-descending, highest default, needLogin only adds
  （需登录） while logged out; labels "<quality> · <episode>" keep the
  default-quality cap and rebuffer downgrade inside one episode.
  Login on m.2bwmv4.com/login (loginHostOverride) while API base stays
  www/mirror; token recovered tolerantly from synced cookies across
  www/m/mirror domains, sent as `authorization` without Bearer;
  /user/info only an explicit not-logged-in reply counts as logged
  out. Portrait posters use the portrait cover layout on this site
  only. Sports live via m.2bwmv4.com/sports + liveDetail, per-source
  Referer (PlaybackSource.referer) for the live CDN. No comments.
  Not compiled, not device-verified; web detail path /detail/<id> is
  assumed for share links.

- Site changes (2026-12-18, device feedback round): 123AV, RouVideo
  and AiDianYing removed (registry/domains/login/capabilities/wiring;
  their repository/crypto/test files are empty stubs). 91Porn restored
  as the fifth site (last in switch order) from the pre-removal
  implementation at 005a971: 91porn.com + www backup, login.php web
  login with per-site cookies, guest-readable comments, guest gate
  for recent videos surfaces a login prompt, covers load directly
  from the media CDN. Final five sites: Hanime1, JavChu, Pornhub,
  Tangxin, 91Porn. A stored current site pointing at a removed site
  falls back to Hanime1; removed sites' local data stays orphaned.
  Portrait-cover layout code kept generic (no current site uses it);
  PlaybackSource.referer kept.
- JavChu covers: image requests for JavChu send a hanime1.me Referer
  (the shared media CDN rejects a javchu.com Referer, blank cards on
  device); cover extraction prefers img.main-thumb / lazy data-src
  and skips placeholder/icon images. HomeBannerSnapshot.description
  renamed to subtitle: `description` collided with NSObject.description
  on the Swift side and rendered the Kotlin debug string.
- Pornhub author: detail parsing widened (structured-data creator in
  @graph/list form, uploader anchor across cn/www wrappers, credited
  models with their profile paths, avatar lazy attrs); author card
  taps through to the /model/<slug>/videos list route.
- Bottom bar order: the iOS 26 search-role tab was pinned to the
  trailing end by the system regardless of stored order; search is
  now a plain tab so the stored order/visibility actually applies.
- Pornhub author root cause (2026-12-18, device screenshot, no avatar
  card): ld+json lives in <head>, parser searched only body; uploader
  selectors missed /pornstar/ hrefs and used .usernameWrap instead of
  .usernameWrapper; credited selector hit the nav menu
  (.pornstarsAndModelsWrapper) instead of .pornstarsWrapper
  a[data-label=pornstar]. Fixed against live cn detail pages (model/
  pornstar/channel uploads): doc-wide ld+json, .userBoxWrapper
  .usernameWrapper anchor, img.userAvatar, credited chips retained.
  Model profile list is /model/<slug>/videos/upload (plain /videos is
  empty); pornstar/channel/user use /videos. Views normalized (site
  "3.5M 次观看" no longer doubles the UI suffix).
- Bottom-tab labels off still showed text: accessibilityLabel on the
  icon-only tab label was adopted by the system as the tab title.
  Removed in both modern Tab and legacy tabItem branches; bare Image
  centers vertically. Not compiled yet (1 Appcircle build left).
- 91Porn author (2026-12-18): detail author row is
  #videodetails-content a[href*=uprofile.php] whose text is only the
  label 作者/From (or empty); the name sits in span.title-yakov >
  span.title, guests see obfuscated 登录可见. parseAuthor extracts
  UID + name (guest card shows 登录可见), genre uprofile.php?UID=…
  fetched as the works list in search(); no avatar on detail, site
  logo fallback. Banned videos keep the same author block.
- AVToday sixth site (2026-12-18): avtoday.io /chs/, 新片上架/人气视频
  + 16 catalog categories, cards .video-card[data-spcode], detail
  番号/标题/上架日期/女优/标签 rows, actress /chs/actor/<name>.html,
  related /api/related_video/<code>.html JSON, playback /player?s=
  m3u8_url else signed video_link MP4 (UA-bound, site Referer).
  Search /search?s= is Cloudflare-challenged (403 cloud-verified);
  in-app verification flow applies. No account, no comments.
- MissAV restored (2026-12-18) from b11f8aa whole file: missav.fans +
  missav.media/missav.mrst.one mirrors (all 200 cloud-verified),
  /cn/ categories+genres, packed-script HLS, actresses/ route, no
  comments, cn/login account. Detail packed script + actress/genre
  links cloud-verified on a live slug.
- JavChu removed (2026-12-18): enum/domains/login/comments/
  capabilities/repository wiring/migrations/imageReferer special
  case all gone; Hanime1 domains stay hanime1.me/.com/hanimeone.me
  (javchu.com NOT re-added); stored javchu site falls back to
  Hanime1, local data orphaned. Final six sites: Hanime1, Pornhub,
  Tangxin, 91Porn, AVToday, MissAV.
- MissAV home black-spinner (2026-12-18, cea6848): cloud all 3 domains
  200 on /, /cn/, today-hot, search, detail (~1-1.6s, div.thumbnail
  structure unchanged). Device-side failure path was unbounded-feeling:
  serial category-order scrape (30s client timeout) then 8 concurrent
  sections (30s each). Now scrape runs parallel with sections, scrape
  bounded 10s, each section bounded 15s; all-fail rethrows first error
  (CF -> verification sheet, timeout -> error state with retry/verify).
  CF presenter stuck isPresenting flag (no host, no pending retry) now
  recovers instead of wedging waiters forever. Not compiled/device-verified.
- 91Porn author card (2026-12-18, device cea6848): subtitle leaked the
  raw route uprofile.php?UID=… (ArtistCard filter only excluded '/' and
  blogger:); now also excludes '?', '=', uprofile prefix and genre==name
  (all sites' route genres covered). Name stayed 登录可见 while logged
  in: the detail name span has empty text, the visible name is assembled
  from data-* fragments by a generated CSS ::before{content:attr(…)}
  rule (guest fragments resolve to 登录../Login to vi.., cloud-verified);
  parseAuthor now resolves that CSS attr() content and rejects masked
  fragments, so a logged-in page should yield the real name (device
  check pending). Tapping the card listed nothing: uprofile.php is a
  profile page (guest 302 to login, no cards); the works list is
  uvideos.php?UID=…&type=public (guest 200, well-sm cards match
  parseCards, page=N pagination) — search() now fetches uvideos while
  genre keeps the uprofile route string. Not compiled/device-verified.
- Site change (2026-12-18): MissAV removed entirely (enum/domains/
  login/comments/capabilities/wiring; repository file empty stub;
  stored missav site falls back to Hanime1, local data orphaned).
  Jable (jable.tv + fs1.app backup) and 汤头条 (tangttiao.cc +
  m.tangttiao.cc backup) added. Final seven sites: Hanime1, Pornhub,
  Tangxin, 91Porn, AVToday, Jable, Tangtoutiao.
- Jable: cloud IP gets Cloudflare 403 on both domains, structure
  follows the previously shipped Jable source (KVS layout): rails
  最近更新/新片上架/本周热门/中文字幕/无码 bounded concurrent, category
  table scraped from /categories/ ordered by home-page link order,
  search /search/?q=, detail h4/og:image/a.tag/div.models actress
  card (site avatar else logo, tap /models/<slug>/ list), related
  cards, var hlsUrl HLS with site Referer. No account, no comments.
  Device check pending (CF verification first).
- Tangtoutiao: cloud-verified guest 200 (m.tangttiao.cc 301 to
  apex), rules cross-checked with the shipped 汤头条 source: home
  推荐/最新 rail + preferred category rails, ~150 nav categories
  scraped in site order as entries, /category/cate<N>/<page>/,
  /search/<kw>/<page>/, /tag/<name>/, stui cards (ad cards filtered
  by /video/ href), detail span.title/span.people/.video-tags,
  热门推荐 related, #article-videos data-url + data-cdnline HLS
  (fallback origin fgds54gg.sxtmo.com when omitted). No account, no
  comments, detail names no author so no author card.
- MissAV re-added (2026-12-18, David: b55890a build works again):
  restored from b55890a (repository incl. cea6848 bounded home,
  enum/domains/login cn/login/comments-off/CF/logo/wiring) alongside
  Jable/汤头条. Final eight sites: Hanime1, Pornhub, Tangxin, 91Porn,
  AVToday, Jable, Tangtoutiao, MissAV. Stored missav site and its
  per-site data/section order work again (rawValue unchanged).
- 91Porn author name tofu (2026-12-18, b55890a device): guest
  fragments are plain UTF-8 (登录../Login to vi..), but the same
  attr() mechanism on the uvideos header ships hidden decoy spans
  (opacity:0/offscreen, shuffled fragments) beside the visible one.
  parseAuthor now only takes candidates from visible spans (direct
  hidden rules excluded; parent>.class display:none honours its
  nth-child/nth-last-child display:inline override), decodes
  entity/CSS-escape fragments, and rejects private-use/replacement/
  control assemblies (iOS tofu) with 登录可见/91Porn 博主 fallback.
  Simulated on fetched guest detail/uvideos samples + constructed
  logged-in decoy/entity/PUA samples. Device check pending.
- PlayHub name + icon (2026-12-18, David): display name PlayHub
  (CFBundleDisplayName; bundle id com.david.multisiteviewer unchanged
  for overwrite installs; log-path text updated in swift + xcstrings).
  Liquid-glass red-play icon chosen by David; stored as base64 text
  scripts/app-icon-1024.png.b64 (snapshot push cannot carry binaries),
  decoded by scripts/generate_app_icon.sh from project.yml pre-build
  script and Codemagic step before xcodebuild/actool. AppIcon set is
  single-size 1024 universal; script drops legacy per-size PNGs in
  the build tree. Local AppIcon-1024.png synced for reference only.
- Manga module (2026-12-18, David): built-in 漫小肆 first, native Swift
  only (iosApp/Features/Manga/, no Kotlin/plugin runtime, Aidoku-style
  UI/reader, own code). app_mode UserDefaults switches video/manga
  roots in place; manga tabs 书库/浏览/搜索/历史/我的, video features
  and settings hidden in manga mode, manga settings hidden in video
  mode; entry Mine → 漫画模式, exit Manga Mine → 切回视频. Source
  rules from our msxhm plugin (7 mirrors jjmhw*.top/mxs13.cc auto
  rotation + manual mirror/custom URL, 4 listings, 4 ranks, 23 tags,
  search/detail/chapters/pages); cloud-verified 2026-12-18 all 7
  mirrors 200, home/detail/chapter/search/rank parse, cover/page
  images on jjmhw13.one load without Referer checks. Reader: vertical
  scroll + LTR/RTL/vertical paged, double page, crop borders, tap
  zones + invert, preload count, brightness, progress display, page
  gap, background, image quality, auto scroll, hide bars on swipe —
  settings grouped Aidoku-reader style. Library/history/progress
  local (UserDefaults), chapter downloads to
  Documents/MangaDownloads/<chapterId>/ with offline reading.
  splitWidePages setting stored, wide-page splitting not yet applied.
  Not compiled yet; device check pending.
- Manga build fix (2026-12-18): first compile of cfb33ef failed with
  one error — MangaReaderView preload used async
  ImagePipeline.loadImage(with:), but this Nuke version only exposes
  loadImage(with:completion:); switched to completion form. Also
  labelled MangaCoverGrid onLastItemAppear trailing closure
  (deprecation warning). Deep-scanned Manga files for implicit-member
  inference and other assumed async APIs: remaining awaits are
  internal/URLSession, alignment/edge arguments all typed contexts.
- Manga reader rewrite + Aidoku UI alignment (2026-12-18, David device
  report: vertical reader showed page only in top half over black).
  Root cause: SwiftUI LazyImage page sizing in a lazy stack did not
  derive cell height from the image aspect ratio. Reader page layer
  rewritten Aidoku-architecture style (own code, no Aidoku source):
  UICollectionView for all modes, vertical cells full-width with
  height from cached real image aspect ratio (running-average estimate
  before load, anchored layout invalidation when size lands), paged
  LTR/RTL/vertical full-screen paging cells, double-page spreads,
  pipeline prefetch, per-page retry, chapter-end cell. Shell keeps
  toolbars/settings/tap zones/progress; vertical tap toggles bars.
  Manga UI aligned to Aidoku per page: cover grid radius/spacing/title,
  detail synopsis expandable without heading, tag chips, bookmark
  加入书库 button, chapter count header, reader toolbar centered
  title + page slider with both-end labels, inset-grouped settings,
  tab icons (books.vertical/globe/magnifyingglass/clock/person).
  Not compiled yet; device check pending.
- Manga reader page gap default off (2026-12-18, David device
  screenshot: black bars cutting vertical slices). Root cause:
  pageGap defaulted true, vertical layout minimumLineSpacing 8 over
  black background. Default now false in reader + settings, key
  versioned to manga.pageGap.v2 so stored v1 values migrate to
  seamless; toggle retained. Aidoku vertical default is seamless.
- Manga vertical slice misalignment fix (2026-12-18, David device:
  gap off but slices cropped/misaligned). Causes: vertical cells
  used scaleAspectFill (estimated-height cells rescale/crop the
  slice), ratio landing only invalidated layout for visible items
  (prefetched pages kept average-ratio heights), cell height was
  rounded. Now vertical is scaleAspectFit full-width uncropped
  (fill only paged crop-borders), every learned per-URL ratio
  triggers a coalesced anchored layout refresh, cell width =
  bounds width and height = width x real ratio unrounded.
- Manga reader toolbar Aidoku floating glass (2026-12-18, David
  Aidoku device screenshot): top floating glass circles (xmark
  close, list.bullet chapter list sheet), centered chapter title,
  right glass capsule reading-settings entry; bottom floating
  glass progress capsule with draggable red progress line,
  current/total, remaining pages. Tap toggles bars. Prev/next
  chapter + auto-scroll moved into the chapter list sheet.
- Manga reader aligned to Aidoku source details (2026-12-18, read
  Aidoku/Aidoku d30cb17 Reader sources, own code): registered
  defaults tapZones off, hideBarsOnSwipe off, pagesToPreload 2
  (keys versioned v2), background black; webtoon defaultRatio
  estimate 1.435, current page probed at viewport middle, bounces
  and scrollsToTop off, zero insets, hidden indicators; toolbar
  close+list.bullet left, settings capsule right; bottom slider
  metrics 3pt track inset 12, white 18.5x12 thumb, 10pt labels,
  current/total centered, pages-left trailing hidden at zero,
  selection haptic while dragging.
- Manga browse home Aidoku shelves (2026-12-18, David comparison):
  top chips single scrollable row (home, 4 lists, 4 rankings,
  genre index, all 23 genres), home = 8 shelf sections (recent,
  popularity, new, latest, ongoing, completed, finished ranking,
  recommended) horizontal covers + more to full grid, genre grid
  at home bottom; rankings fetched once via /rank.
- Manga detail Aidoku action row (2026-12-18): full-width pink
  continue button labelled 继续阅读 第N章 (number parsed from
  chapter name, index fallback), favorite is small bookmark icon
  by the cover; named HTML entities extended (&hearts; etc.);
  duplicate navigation title removed.
- Manga batch (2026-12-18): wnacg source with web login + Korean
  tag login gate, source switching, per-source isolation; Aidoku
  downloads page (totals, wired settings, grouped series, chapter
  list, manifest v2); Aidoku reader settings full groups wired;
  Aidoku bookshelf (search, menu, sort/filter, unread badges,
  title-over-cover); author works lists per source; detail menu
  (share/mark all/download/select chapters).
- Manga batch compile fix (2026-12-18): MangaReaderView
  duplicateKey regex literal had invalid escape `\.` in a plain
  string; escaped to `\\.`. Deep-scanned all Manga Swift files
  for invalid escapes in plain string literals: no others
  (remaining regexes are raw strings).
- Manga rank shelf covers fix (2026-12-18, David device screenshot:
  browse home 人气榜/新书榜 covers blank, titles present). Root
  cause: /rank rows from #2 down are text rows (.mh-itme-top) with
  no <img>; the cover is the hover tip's .mh-cover.tip
  background-image, and parseRankRow only looked for img. Now it
  uses coverURL (mh-cover background first). Cloud-verified
  2026-12-18: /rank 200 on jjmhw9/jjmhw8/mxs13, all 4 rankings
  parse 1 top card + 9/9/9/13 rows with covers on jjmhw13.one,
  cover URLs 200 image/jpeg with and without UA/Referer. Also
  月榜 (between 总榜 and 完结榜, not a catalog ranking) now
  terminates the 总榜 section instead of leaking into it.
- Manga module REMOVED entirely (2026-12-18, David: 去掉漫画功能).
  All 12 Features/Manga files stubbed empty (snapshot push cannot
  delete), app_mode root switch and MineView 漫画模式 entry removed,
  reader orientation helper and wnacg image-referer special case
  removed. Stored app_mode=manga is now ignored: root is always the
  video tab view. Video eight sites untouched.

- AVToday search CF + verification completion audit (2026-12-18,
  David device: home fine, search popped CF; verification sheet
  showed normal content but stuck on 正在打开验证页面/取消).
  Root cause: only AVToday /search is challenged (cloud: /search
  variants 403 Just a moment; home/catalog/detail 200, home cookies
  jsessionid/lang do not pass search, catalog/<kw> is a generic
  fallback list, no search API). Verification opened the home page,
  which issues no cf_clearance, and completion required that
  cookie, so it could never finish. Fixes, all eight sites share
  the flow: (1) AVToday challenge URL is /search?s= itself (91Porn
  stays /index.php, others home — Hanime1/Jable whole-site CF,
  MissAV/Pornhub/糖心/汤头条 home 200 no clearance needed);
  (2) completion is content-based: real page text with no
  challenge markers (title/form/stage/_cf_chl_opt), or main-frame
  2xx without cf-mitigated, completes regardless of readyState or
  cf_clearance; 91Porn age gate still counts as gate until entered;
  embedded Turnstile on a normal page no longer blocks; cookies
  sync best-effort (shared layer no longer requires cf_clearance,
  login/CSRF still protected), status importing->resolved, button
  完成, sheet auto-closes and the original request retries.
- Bottom bar Aidoku/iOS 26 style (2026-12-18, David): main capsule
  (home/history/favorites/mine per stored order/visibility, labels
  toggle live) + search as the fixed separate round glass button
  at the trailing end via Tab role .search. Search is out of
  ordering/visibility (settings list no longer shows it, stored
  orders containing search are filtered, maxVisible=4 counts the
  main capsule only, openSearch no longer unhides anything).
  Tapping the round search button expands/morphs into search:
  SearchView uses searchable(isPresented:) presented on appear, so
  the iOS 26 bottom bar morphs into the search field (Aidoku form).
- Search results Aidoku grid (2026-12-18, David): always a cover
  grid, no list mode (old SearchResultRow stubbed). Two columns on
  phone (Aidoku three portrait columns scaled to 16:9 video covers;
  portrait-cover sites keep their ratio), spacing 12, side inset 16,
  plain system background, no card surface, cover corner radius 8,
  footnote two-line title under the cover, artist/time footer,
  watched badge + progress and duration/views overlays kept,
  pagination on cell appear + footer. iPad column preference still
  overrides via VideoCardGrid.
- Search bottom-bar shrink animation Aidoku/iOS 26 alignment
  (2026-12-18, David asked whether ours matched Aidoku after results
  load). It did not: tabBarMinimizeBehavior(.never) disabled the
  shrink entirely and results scrolling kept the keyboard up. Now
  minimize behavior is dynamic — .onScrollDown only while the search
  tab is selected (main tabs stay .never per earlier preference) —
  and search idle/results scroll views dismiss the keyboard
  immediately on scroll (Aidoku behavior), so submitting keeps the
  field presented, scrolling results shrinks the bar to pill +
  search field, scrolling up re-expands, system X cancels back to
  the full bar. Not compiled yet; device check pending.
- Bottom bar separation fix (2026-12-18, David device: search still
  inside the single capsule with label, search field on top, no
  morph). Not the ordering data: parseOrder filters stored .search
  out and visibleTabs only ever contains main-capsule tabs.
  Aidoku uses UIKit UISearchTab + automaticallyActivatesSearch with
  fixed-placement tabs. Our SwiftUI equivalent was mis-wired two
  ways: searchable was attached inside the search tab's navigation
  stack (renders as a top bar; Apple pattern attaches it to the
  TabView so the system detaches the search-role tab and morphs
  the bottom bar into left pill + field + close), and the search
  tab carried a custom label while TabBarLabelSync rewrote its
  UIKit item title (role supplies default label/symbol/pinned
  placement). Now: keyword/presentation state at app root,
  searchable on the modern TabView with onSubmit routed via launch
  request, search Tab has no custom label, label sync touches main
  capsule items only, tapping search re-presents the field.
  Ordering/visibility/labels toggle unchanged. Device check
  pending: detached round button, morph on tap, shrink on results
  scroll, X cancel restores.
- Search field placement Aidoku check (2026-12-18, David: field
  above keyboard while typing, shrinks into bottom bar after
  confirming). Aidoku source: UIKit UISearchTab with
  automaticallyActivatesSearch, search page is a UIViewController
  with navigationItem.searchController (UISearchController,
  preferredSearchBarPlacement .stacked,
  hidesNavigationBarDuringPresentation) — the above-keyboard /
  shrink-to-bottom-bar motion is iOS 26 system behavior for a
  search controller inside the search tab, not custom code.
  SwiftUI equivalent is searchable on the TabView (done above);
  added explicit keyboard resign on submit so confirming shrinks
  the field into the bar while staying presented.
- Ninth site 糖心2 (2026-12-18, David: 新增视频站 糖心2 只要糖心的
  资源): 麻豆影视 madouvide.net 糖心Vlog zone only (~3000 items,
  36/page), appended after MissAV in switch order. Home 最新更新
  (zone) + 本周/本月热门 (hot rails filtered to 糖心 titles) + 21
  label entries (label/search lists likewise filtered to 糖心
  titles, so non-糖心 studios never leak). Author name parsed from
  the title tail (・作者 / -作者 / 【作者】, 63/72 on zone pages)
  for the author card (avatar empty -> site logo, subtitle route
  author:<name> hidden); tap searches the author filtered to 糖心.
  Playback decryption replicated natively and cloud-verified on two
  details: __PAGE__PARAMS__ last-32-char XOR key -> embedUrl token,
  token last-10 expiry md5[8..24] reversed XOR key -> direct HLS
  stream (pure-Kotlin MD5, no WebView, no Referer, no AES). No
  account/comments. Not compiled yet; device check pending.
- Fix (2026-12-18): Tangxin2 cleanAuthorName empty char literal
  compile error at line 399; trim set now ・/·/space/full-width
  space. Deep scan: no other empty/invalid char literals in
  Tangxin2 or shared Kotlin.
- Ninth site renamed 集合站 and rebuilt on the madou plugin CMS API
  (2026-12-18, David: 根据刚做的插件把这个网站重新做一下 / 其他分类也
  补上去 / 站名改叫集合站): internal id stays tangxin2, display name
  集合站 everywhere. Data source is now api.php/provide/vod with the
  plugin domain rotation 91md.me -> www.91md.me -> madou.io ->
  www.madou.io, remembering the first domain that answers; user-picked
  domain tried first. All 20 plugin categories in plugin order
  (糖心Vlog first), home 最新更新 + first five category rails fetched,
  remaining categories as entry sections; catalog/home-section options
  carry all 20. Lists ac=detail[&t=]&pg= (30/page, 糖心Vlog total
  2091, site total 42489); search site-wide ac=list&wd= ids then
  ac=detail&ids= batch (detail search returns nothing on this CMS);
  detail ac=detail&ids=, vod_play_url direct HLS, bare-IP covers
  rewritten to t27.cdn2020.com. Author card still parsed from the
  title tail (vod_actor first when present), tap searches the author
  site-wide. Old madouvide.net zone parsing/decryption deleted.
  Cloud-verified: latest/糖心/麻豆/性视界 lists, author search,
  detail, m3u8 and cover 200. Not compiled yet; device check pending.
- 集合站 author positions + full-field audit (2026-12-18, David:
  作者有的在标题中间/开头/结尾，封面什么的别漏了): 1800-title
  cloud sample across all 20 categories (3 pages each). Author
  sits at the start (HongKongDoll玩偶姐姐.… 87, uploader prefix
  tenshigao-/pding-), the middle (厂牌.编号.作者.标题 dominant,
  322/384 vod_actor values in segment 2; 厂牌.作者.标题), or the
  end (标题-作者). Parser rewritten for all three positions with
  code-dash/long-suffix false-positive guards: title-parse hits
  415/1800 -> 1127/1800, vod_actor match 0/384 -> 373/384
  (vod_actor/vod_author still win when present). Field audit
  (180-item sample): cover vod_pic 179/180 (148 bare-IP rewritten
  to t27.cdn2020.com, spot-checked 200 image/jpeg; thumb/slide/
  screenshot fallbacks added, http upgraded), duration
  vod_remarks 80/180, date vod_time 180/180 (+vod_pubdate
  fallback), category type_name/id, tags vod_tag/vod_class
  (+area/lang/year when present), intro vod_content (+vod_blurb
  fallback; both empty in sample), play vod_play_url 180/180 with
  vod_play_from line names when multi-line, related vod_rel_vod
  ids when filled else same category, views vod_hits. Not
  compiled yet; device check pending.
- Nine-site intro/description audit (2026-12-18, David: 有的没有实际
  简介参数，几个站都查下): cloud-sampled detail pages/indexes.
  Hanime1 caption is a real intro (CF-blocked from cloud, original
  parser kept, blank guard added). Pornhub ld+json description is SEO
  boilerplate and no uploader description block exists — boilerplate
  filtered, credited-actors line dropped from intro. 糖心Vlog index
  desc is real but only 124/1755 rows; og:description is a generated
  template that was overwriting it — now index desc wins, og suffix
  after 题材 segment is fallback, generic suffix dropped. 91Porn
  guest detail has no 简介 block in samples; parser returns null.
  AVToday meta description is "<code> <title>" — no separate intro;
  only materially-longer-than-title meta kept. Jable CF-blocked from
  cloud; same SEO-meta guard applied. 汤头条 meta is site-wide
  boilerplate, description stays null. MissAV og:description is
  site-wide boilerplate (already filtered), no intro block in sample;
  line-clamp fallback guarded against title. 集合站 vod_content/
  vod_blurb empty across 210 sampled rows / 7 categories — field
  exists but unfilled, stays hidden. Detail UI already hides empty
  intro; VideoFeature now trims/empties whitespace descriptions.
  Not compiled yet; device check pending.
- Bottom bar UIKit container (2026-12-18, David device 38c2609:
  search STILL inside single capsule with label, field on top;
  search animation wrong). SwiftUI Tab(role:.search)+TabView
  searchable route abandoned after two device failures (build SDK
  27 also makes the search tab stay in-bar by default). Root is
  now a real UITabBarController (Aidoku structure): main tabs are
  fixed-placement, non-hidable UITabs in stored order/visibility
  with live label toggle (nil item titles when off); trailing
  UISearchTab with automaticallyActivatesSearch detaches into the
  separate round button, tap morphs into the field above the
  keyboard, confirm resigns keyboard keeping search active so
  the field shrinks into the bottom bar, results scroll-down
  minimizes (tabBarMinimizeBehavior .onScrollDown on search tab,
  .never elsewhere), cancel restores the full bar, re-tap after
  cancel re-expands. Each tab hosts its SwiftUI content in a
  hidden-bar navigation controller; search page carries a real
  UISearchController (stacked placement) on its navigation item.
  Keyword/launch/activation state moved to shared SearchFieldState
  observed by SearchView. Reselect pops the tab's SwiftUI stack
  to root; pushed-page tab-bar hiding now also drives the UIKit
  tabBar via TabBarVisibilityController.onVisibilityChange.
  Ordering/visibility/labels settings unchanged. Not compiled
  yet; device check pending: detached round button, morph,
  field above keyboard, confirm shrink, scroll minimize/expand,
  cancel restore, ordering/labels live, detail hide/restore.
- Search submit bounce fix (2026-12-18, David device video on
  11f173f: detached button + field above keyboard OK, but tapping
  the keyboard search key resigned the keyboard and jumped back
  home with no results). Root cause: the container only hooked
  the legacy tabBarController didSelect viewController callback,
  which the UITab API no longer delivers (Aidoku hooks
  didSelectTab on iOS 18+), so SwiftUI selectedTab stayed .home
  and every update() (typing/submit re-renders) forced the UIKit
  selection back home underneath the active search presentation;
  resigning revealed home. Fix: implement didSelectTab sharing
  handleSelection with the legacy callback; update() only pushes
  the SwiftUI selection into UIKit when it actually changed
  (programmatic switch), never stomping the user's tap; begin
  editing/submit pin selection to the search tab. Submit still
  only resigns the keyboard, search stays active and shrinks
  into the bottom bar over results. Not compiled (quota spent);
  device check pending.
- 集合站 author works empty + avatar square (2026-12-18, David:
  作者卡点进去空的（小桃），应该是标题里有作者名关键词的数据；
  头像方块占位). Author works are a title-keyword search
  (wd=作者名). Cloud: ac=detail&wd=小桃 total 172 full items in
  one request, 樱桃奈 1, 糖心 2084; the old two-step ac=list +
  ac=detail&ids= chain is now only the empty-result fallback.
  Avatar: 集合站 /favicon.ico is 404 so the logo substitute was
  a grey square; logoURL now points at the template logo.png
  (200 image/png) and the card clips the logo into a circle.
  Not compiled (quota spent); device check pending.
- 集合站 covers + all-category shelves, other sites lazy shelves
  (2026-12-18, David: 下面分类封面不显示（天美/蜜桃）; 20分类全是
  栏目货架带更多不要底部按钮网格，栏目排序含全部; 其他站也看看).
  Cover root cause: bare-IP covers were rewritten to
  t27.cdn2020.com, which only serves recent 糖心 covers; older
  categories 404 there. Raw IP URLs are 200 image/jpeg with a
  verifying cert — cloud-checked first cover of all 20
  categories. Rewrite removed. 集合站 home now fetches latest +
  all 20 category rails, no entry sections. Other sites audited:
  Hanime1 already all fetched rails (kept); Pornhub (101 cats),
  糖心 (tags/bloggers), 91Porn, AVToday (18), Jable, 汤头条
  (~150), MissAV each had fetched rails + entry-only category
  button grid — entry sections now render in section order as
  lazy title+card shelves （更多 included), loading the same
  request as the 更多 list when scrolled into view; button grid
  deleted. Not compiled (quota spent); device check pending.
- Home retry spinner + tab selection jump (2026-12-18, David
  device video: 集合站 home failed, retry spun forever; tab
  selection jumped). Selection jump was the same root cause as
  search submit (legacy didSelect never delivered under UITab,
  update() forced home) — fixed in 17d4a82. Home load now has a
  60s overall bound and a cancelled current load lands on the
  failed state instead of .idle (rendered as an endless spinner
  with no retry). 集合站 home: 21 rails fetched in batches of 7
  (12s per-rail timeout) instead of all at once with domain
  rotation retries; a failed rail becomes an entry section the
  UI lazy-loads as a shelf, whole page only fails when every
  rail fails. Not compiled (quota spent); device check pending.
- Pornhub category shelves empty + 集合站 home spinning
  (2026-12-18, David device: Pornhub 最高分/字幕/最长/青春少女
  shelves title-only, 更多 list empty, refresh left every shelf
  blank; 集合站 home spun forever). Cloud-verified Pornhub list
  endpoints fine (/video?o=tr 31 cards, c=732 30, o=lg 32,
  c=37 redirects /categories/teen 30) and 集合站 CMS ~1.4s.
  Fixes: home-section lists/shelves hand the "<title>|<genre>"
  key straight to the site repository (all parse after "|";
  MissAV/糖心 gained that), skipping the per-shelf catalog load
  whose homepage scrape burst with 100+ shelves; lazy shelves
  fetch through a 3-wide gate, cache loaded cards in memory,
  show loading/retry instead of blank, and rebuild on home
  refresh (loadCount) so failed shelves retry; Pornhub browse
  lists returning zero cards on a 200 now throw (gate/soft-block
  surfaces as retry, not empty) and home rails fetch in batches
  of 3; 集合站 home returns all category titles immediately as
  lazy entries (only 最新更新 fetched, bounded, for banner) so
  the page never waits on 21 rails. Not compiled; device check
  pending.
- 集合站 search + author works empty (2026-12-18, David device:
  搜索不出结果；作者粉色情人点进去也空）. API itself fine —
  cloud `ac=detail&wd=` on 91md.me/www.91md.me/madou.io all
  200 code 1 （糖心 total 2084, 小桃 172, 黑丝 1422, 粉色情人 79,
  樱桃奈 1). Root cause was encodeQuery: it tested each UTF-8
  byte with Char.isLetterOrDigit(), which also matches Latin-1
  letters, so bytes like 0xE7 ('ç') slipped through unescaped
  and Ktor re-encoded them as UTF-8, corrupting every Chinese
  keyword — replaying the buggy encoding cloud-side returns
  total 0 for all samples above. Fixed to ASCII ranges (as
  MissAV already had); same bug fixed in Jable/AVToday/汤头条
  encodePathSegment. Not compiled; device check pending:
  集合站 keyword search + author tap （粉色情人）.
- 集合站 full audit (2026-12-18, David: 集合站里面都要修).
  Cloud-verified every surface: all 4 domains code 1 total 42489;
  all 20 categories p1/p2 30+30 no overlap (totals 糖心2091 …
  91视频13227), last page partial, beyond-last empty code 1;
  search pagination 粉色情人79/3页 小桃172/6 糖心2084/70 黑丝1422/48;
  fields on 1170 items: cover 1169 (14 http dead-host pics, 1
  empty — site data, placeholder), duration remarks ~73% all
  mm:ss, date 100%, hits 100%, play_url 100% https m3u8 single
  line mahua (1 item carries a backup episode = 线路2), actor
  ~19% single name, class=category name (deduped), content/
  blurb/tag/rel_vod unfilled; detail m3u8+segment 200 across
  categories, no AES, any/no Referer; logo png 200 on 91md.me
  and madou.io; detail page URL 200. Code-checked: home titles-
  first lazy shelves + banner from 最新更新, 更多/tag/author
  routes, section order per-site keys, favorites/history per-site
  store, download HLS generic path + URL refresh via detail.
  Fixes: user-picked preset domain now actually tried after the
  remembered working domain (was skipped, rotation always won);
  per-domain 15s bound so a hanging domain cannot eat 30s x4
  before rotating; failed remembered domain cleared instead of
  retried first every request; empty/unknown genre falls back to
  最新更新 instead of a silent 糖心Vlog list. Not compiled;
  device check pending.
- Tenth site ASMRHoney (2026-12-18, David: 增加asmrhoney到软件里面):
  asmrhoney.com static JSON catalogue, appended after 集合站.
  Cloud-verified: clips-page-1 newest 48, clips-search full index
  3252 clips (~3 MB, cached 10 min) for category/creator/keyword
  search, clips/<slug>.json detail with direct cdn mp4 (range OK,
  no Referer) + background m4a second source, streamers.json 280
  creators (display name/avatar for author card, tap lists their
  clips), audio.json 326 mp3 tracks as 音频 section (audio: code
  prefix). Home 最新发布 fetched + 热门/中文/音频/37 trigger
  categories as lazy entry shelves; catalog + section order carry
  all. No account/comments. Not compiled; device check pending.
- Site-switch speed (2026-12-18, David: 站与站切换有点慢): home
  snapshot cache per site (UserDefaults JSON, 3 most recent resident
  in memory) renders immediately on switch and refreshes behind it
  (fresh <10 min skips the refresh; background failure keeps the
  cached home instead of an error page). Idle prefetch: 3s after
  launch/switch, other sites' homes load sequentially at background
  priority into the cache (fresh skipped, failures silent, no CF
  sheet from prefetch). Recent-3 site environments kept alive and
  reused on switch back (keyed site+base/home URL so domain/mirror
  changes rebuild); prefetch uses throwaway environments so it never
  evicts a recent site. AppDomain gained per-site base/home URL
  resolution. No UI/function change. Not compiled; device check
  pending: switch speed, cached home then refresh, no stale-domain
  reuse after domain change.
- Detail-page first frame (2026-12-18, David: 点视频进去加载慢):
  card data (cover/title/artist/views/date) now travels with navigation
  as VideoDetailPreview from home banner/rails/lazy shelves, search,
  artist, related, history and favorites; the detail page renders that
  skeleton immediately (cover in the player slot + spinner, title/meta,
  redacted placeholders) while playback sources/description/related
  load behind it, instead of a blank full-page spinner. Comments start
  loading in parallel with the detail on comment sites instead of on
  first opening the 评论 tab. Deep-link/series pushes without card data
  keep the plain spinner. Not compiled; device check pending.
- 91Porn CF verification loop (2026-12-18, David device video: home
  failed, verification page loaded the real logged-in 91 home,
  auto-closed, retry spun and failed again; David guessed it closed
  too fast). Root cause was not timing: cloud-checked 91Porn's real
  200 home/category pages (full of video cards) embed Cloudflare's
  JSD script `/cdn-cgi/challenge-platform/scripts/jsd/main.js`, and
  hasCloudflareChallengeBody matched the bare "challenge-platform"
  substring, so every native 200 was thrown as CloudflareBlocked —
  verify, sync, close, retry, blocked, forever. Fix: challenge
  detection keeps only strong interstitial markers (_cf_chl_opt,
  challenge-form/stage/running, Just-a-moment title, orchestration
  endpoints excluding scripts/jsd/); 91Porn fetch never throws CF
  when the page already carries video cards. Sync also hardened per
  David's guess: after the first cookie import the sheet waits
  800ms, re-reads the WebView cookie store, and syncs again if
  anything changed before resolving/auto-closing, so clearance
  cookies landing a beat after content are not missed. Test added
  for the JSD false positive. Not compiled; device check pending:
  91 home loads after verification without looping.
- Home top-right site switcher (2026-12-18, David: 主页右上角加切换
  站点功能; David then chose the three-dot style): plain ellipsis (no drawn circle)
  button beside the 首页 large
  title and in the scrolled inline title bar (also overlaid on the
  loading/failed states so a failing site can be left immediately);
  tap opens the ten-site menu with a checkmark on the active site,
  switching reuses the same confirm alert + AppDomain.applySite path
  as 我的 → 来源. Not compiled; device check pending.
- Root large titles raised (2026-12-18, David: 高度往上提提):
  system large titles sat below a full inline-bar row with a large
  blank gap under the Dynamic Island. Tab roots （首页/收藏/历史/我的/
  搜索） now draw the large title in content right below the safe
  area (RootLargeTitle, system bar hidden at root only; pushed
  pages keep the system bar/back button). Home pulls its scroll
  content up into the invisible inline-bar inset with negative
  top padding; the scrolled inline title bar is unchanged.
  Not compiled; device check pending.
- Search Chinese IME composition fix (2026-12-18, David device:
  pinyin tiaojiao candidates flashed and vanished, leaving
  English letters). Root cause: every keystroke during IME
  composition wrote the @Published keyword, re-rendering the
  app; the container update then wrote back into the search
  field, cancelling marked text. Now textDidChange only syncs
  committed text (markedTextRange nil; picking a candidate
  fires it again), syncSearchText never assigns while
  composing, and tab item title sync skips when already
  correct instead of churning on every update. Not compiled;
  device check pending: pinyin composition + candidate pick.
- 糖心Vlog official API (2026-12-18, David: 内置暮色同款/列表用官方的/
  作者页官方接口/VLOG): TangxinSiteRepository rewritten on txapi —
  home navBlock id=1 official sections (ads skipped) + VLOG lazy shelf
  (search/movie canvas=short order=rand, also a catalog category),
  keyword/tag search search/movie, author card from detail actors
  (real avatar), author works search/movie home_id=<uid> order=new
  (profile endpoint user/home home_id verified), detail movie/detail
  with both play lines. Envelope: JSON {token,deviceId,data} gzip +
  AES-256-CBC (HMAC-SHA256 key from uuid) + MD5 sign headers, pure
  Kotlin TangxinCrypto (MD5/SHA256/AES/gzip inflate). Account token
  refreshed from distribution splash config (18 http IP:6868 lines,
  AES-128+gzip, token_txvlog item), cached 30 min, one refresh retry
  on status n; cloud-verified full-length VIP playlist (519 segments)
  vs 8-segment preview. API bases: 7 official lines in AppDomain
  domain options (stored tangxinvlog.pro falls back to line 1),
  repository rotates + remembers working line. Logo/share point at
  official web front txxkl7s60j.com. NSAllowsArbitraryLoads added for
  the http splash lines. Old static-index ids in favorites/history
  will not resolve on the official API. Not compiled; device check
  pending: home/VLOG/search/author/detail full playback.
- Compile fix + bottom bar (2026-12-18, David: 下一版改底栏下滑缩小
  上滑展开隐藏右边放大镜): TangxinCrypto SHA-256 state destructured
  8 values from List (Kotlin only component1-5) — replaced with index
  reads; deep scan found no other >5 destructuring. tabBarMinimizeBehavior
  now .onScrollDown on every tab (was search-only, main tabs .never);
  UISearchTab preferredPlacement .hidden + allowsHiding so no detached
  magnifier button, search still reachable programmatically. Not
  compiled; device check pending: shrink/expand all tabs, search entry.
- Magnifier only hidden while minimized (2026-12-18, David:
  缩小的时候隐藏放大镜): f7824a3 hid UISearchTab entirely;
  corrected — search tab back to .automatic placement (detached
  magnifier visible expanded), MinimizingTabBarController layout
  hook compares bottom safe-area inset to the expanded baseline
  (no public minimized-state API) and flips placement to .hidden
  only while minimized, restoring on expand; never toggles while
  search is selected/active or the bar is hidden by a pushed page.
  Not compiled; device check pending: magnifier hides on shrink,
  returns on expand, search tap still morphs to field.
- Compile fix (2026-12-19): 9bb0b3c failed, UITab.Placement has
  no .hidden member. Placement cases are automatic/default/
  optional/movable/pinned/fixed/sidebarOnly; tab visibility is
  UITab.isHidden (settable). syncSearchButtonWithMinimize now
  flips searchTab.isHidden with minimized state instead of
  placement. Not compiled; device check pending as above.
- 糖心 device fix (2026-12-19, David video: home showed old
  最新发布/丝袜 sections, no VLOG, detail 网络连接失败): root cause
  was the pre-switch home snapshot — snapshot-first rendering plus
  the 10-min freshness skip kept third-party-index sections/ids on
  screen, VLOG (entry-only lazy shelf at the end) never appeared,
  and old ids do not resolve on txapi detail. Fix: tangxin snapshot
  cache key and section order/hidden keys versioned .official-v2
  (old cache/order ignored, official sections surface), VLOG is now
  a real fetched shelf (canvas=short) second on home, splash token
  failure falls back to empty token (nav/detail still answer,
  preview playlists) with 2-min negative cache + 5s/line splash
  timeout instead of blanking the site, playback sources carry the
  API line as explicit Referer. Cloud-verified: VLOG total 5701,
  tapped title detail both lines 549 full segments, m3u8+segment
  200/206 with player UA+Referer. Not compiled; device check:
  home official sections + VLOG second, detail full playback.
- 糖心 device round 2 (2026-12-19, David: VLOG 加载失败/视频还是30s/
  排版按官方/VLOG单独站抖音式上下滑): root cause token splash fetch
  failing on device — 18 bare-IP http lines tried sequentially at 5s
  each (cloud line latency 0.7-9s+), all timed out, empty-token
  fallback gave preview playlists and search/movie status n (VLOG
  shelf load failure). Fix: race all splash lines in parallel (12s,
  first wins), persist token in preferences (6h TTL, stale stored
  token beats empty), negative cache 15s. Covers were blank because
  .bnc is AES-128-ECB encrypted JPEG; CachedRemoteImage now decrypts
  .bnc (CommonCrypto, in-memory cache). Tangxin home sections render
  as official two-column grids instead of rails; snapshot/order keys
  bumped official-v3. VLOG is now its own site 糖心VLOG (tangxinvlog,
  eleventh site, same API lines/token): home tab is a Douyin-style
  vertical paging feed (canvas=short, autoplay current page, loop,
  tap pause, next page source prefetched, load-more near end);
  tangxin home VLOG shelf removed. Cloud-verified: splash race
  winner 2.8s, VLOG total 5701, detail both lines 66 full segments
  no preview, cover decrypts to JPEG. Not compiled; device check:
  tangxin full playback + covers + grid, VLOG feed swipe/autoplay.
- 糖心 device round 3 (2026-12-19, 4f51092: covers still grey,
  playback TLS failure, VLOG status n): cloud re-verified splash
  token, navBlock .bnc covers (200 + AES-ECB decrypt to 1920x1080
  JPEG), playlist 200 on the API line (other lines 404 for the
  same hash, CloudFront host 403 — playlist is line-bound), all 7
  API line certs valid. Device-only failures point at the proxy
  layer: 18 parallel bare-IP http splash connections get dropped
  as a burst (aggregator app's single request works on the same
  network), and the Shadowrocket HTTPS-decrypt (MITM) left on for
  the 7 API domains breaks the player's TLS to the playlist host.
  Fix: splash lines tried sequentially (remembered line first,
  8s/line, Dart UA), status-n errors now say 令牌未拉到/已失效,
  .bnc loader retries 3x, drops Referer, downscales to 640px
  before caching. David must turn Shadowrocket HTTPS 解密 off.
  Not compiled; device check: token/full playback, covers, VLOG.
- 糖心 round 4 (2026-12-19, 拆暮色对照): 暮色封面走 cached_network_image
  + decrypt_image_byte (txvlog 分支 AES-ECB), 请求无 Referer; 播放
  detail 取 play_links.first, base 为 ping 选出的线路; VLOG
  search/movie canvas=short order=rand. PlayHub 限制查: 无域名白名单,
  SiteOriginGuard 只拦跨域重定向, 图片管线对 .bnc 后缀精确匹配
  (带 query 会漏), 播放器带 Safari UA+API 线路 Referer. Fix: API
  7 线路 txapi/ping 并行测速最快胜出并持久化记住 (tangxin_api_base),
  detail 播放绑同一线路; .bnc 改 contains 匹配 + Dart UA + 视图层
  4 轮重试. Token 赋值对照暮色: 请求体 {token,deviceId,data} 无头
  token, 设备指纹写死冒充, splash 下发后本地存, 过期 status n
  强制刷新重试一次 — 与暮色一致, 无额外限制. Not compiled.
- 糖心 round 5 (2026-12-19, 固定参数/时序查): deviceId/sessionId/
  devicefingerprint/指纹头与暮色 interceptor 写死值逐项一致, detail
  参数 {id,lid:"",referer:null} 与暮色 player_page 一致, token 只在
  请求体 {token,deviceId,data}. 云端用我们参数实测: 空 token detail
  status y + free_play.limit=y + 8 分片 preview; 带 token limit=n +
  519 分片 /hls/ 全片. 时序陷阱: callApi 虽等 token, 但 splash 失败
  时空 token 兜底被缓存 15s / 存量 token 6h TTL 内轮换失效时, detail
  仍 status y 给 preview, 只对 status n 强制刷新的逻辑不触发, 播放器
  卡 30s 不重拉. Fix: video() 检测 free_play.limit=="y" 后强制刷新
  token 重拉 detail 一次, 全片才替换. Not compiled.
- 糖心 round 6 (2026-12-19, 5f81fcf 真机 token 仍未拉到/VLOG n/
  30s): 查暮色限制 — box interceptor 只有 time/uuid/token 三头,
  云端 Python-urllib UA 空 token 能拉, 无 UA/设备/IP 白名单, 不是
  只有暮色能拉. ATS 已 NSAllowsArbitraryLoads, Ktor Darwin 无定制
  配置. 差异在真机网络路径: 裸 IP http:6868 被梯子按域名分流绕过
  代理直连/节点拒非标准端口, https API 域名同机正常 (换节点封面
  出来佐证). 域名/https 替代查: https://IP:6868 是明文服务
  (WRONG_VERSION), IP:80 splash 404, ysg.lat 无服务. 同服务器
  <ip>.nip.io / <ip>.sslip.io:6868 云端实测 splash code 200 —
  域名形式走梯子域名规则. Fix: SPLASH_HOSTS 域名形式优先
  (nip/sslip) + 裸 IP 兜底, 6 条一批并发竞速 6s/批 (18 并行曾
  被丢, 逐条 8s 太慢), 记住胜出线路; 令牌未拉到错误带最后失败
  原因. Not compiled (quota 1 left); device check: VLOG 加载/
  全片, 失败截图看错误原因.
- 糖心 round 7 (2026-12-19, 61c9bcb 真机 VLOG 仍令牌未拉到, 截图
  错误被截断看不到完整码): 旧摘要把原始异常 take(60), NSURLError
  Code 恰被切掉. Fix 完整错误码: 每条线路失败收集并归类
  (NSURLError 码+中文义/HTTP 码/线路超时/解析失败), 摘要如
  "54线全败(25s) -1004无法连接×N -1001超时×N 首线host", 一屏看全.
  拉取优化: 批次屏障竞速改错峰对冲 (350ms 错峰启动, 最多 6 并发,
  8s/线, 25s 总截止, 首胜取消其余); 线路顺序改 18 服务器
  nip.io 形式按子网交错优先 (旧顺序头几条是同一服务器 nip+sslip
  重复, 一台死浪费整批), 再 sslip.io 形式, 裸 IP 最后, 共 54 线;
  token 状态 (锁/缓存/失败摘要) 移 companion 共享, 糖心与糖心VLOG
  两实例不再各拉一遍突发; 失败后 8s 冷却 fail-fast, 同一调用链的
  preview 强制刷新/status-n 重试不重复整轮竞速; 负缓存 15s→30s.
  云端实测新顺序首批 nip/sslip 线 splash code 200 token 43 字符
  0.6-0.9s. Not compiled (Appcircle dc456 额度 20/20 已用完);
  device check: VLOG/全片, 失败截图看完整错误码摘要.
- 糖心 round 8 (2026-12-19, 61c9bcb 真机加 DST-PORT/DOMAIN-SUFFIX
  规则后 VLOG 仍令牌未拉到): 域名形式走代理仍被节点拒 6868,
  规则改法无效. Fix 直连: splash 专用 client 绕系统代理
  (iosMain Darwin configureSession setConnectionProxyDictionary
  空字典; expect/actual DirectHttpClient, jvm CIO 兜底), 糖心/
  糖心VLOG companion 共享一个, 注入 client 的测试仍走注入;
  线路顺序改裸 IP 交错优先, nip.io/sslip.io 形式兜底 (直连不
  需要域名规则). txapi 等其余请求仍走原 client 代理路由不变.
  Not compiled; device check: VLOG 加载/糖心全片, 失败截图看
  完整错误码摘要 (直连后若仍 -1004, 是本地网络/运营商拦端口).
- 糖心 round 9 (2026-12-19, cc3af80 直连版真机仍 30s/线路1 播放
  失败; 同机 i短剧源顺序单发走系统代理已全片): 根因判断 —
  直连版把已证明能通的代理路径去掉了, 设备网络直连裸 IP:6868
  不通 (空字典是否真绕代理亦存疑: Apple 只承诺 nil=系统设置,
  且包隧道 VPN 不受 session 代理字典控制). Fix: splash 改顺序
  单发照 i短剧源 (原顺序裸 IP, 8s/线, 记住胜出线优先), 第一遍
  常规 client 走系统代理 (30s 截止), 第二遍直连 client 兜底
  (20s 截止); 直连字典改显式禁用键 HTTP/HTTPS/SOCKS/PAC/
  自动发现 Enable=0, 不再空字典. 并发竞速 (6 并发) 取消.
  糖心默认播放线路改线路2 (真机秒出, 线路1 加载慢; 选集顺序
  不变, 只有一条时仍默认它). Not compiled; device check:
  糖心全片默认线路2/VLOG 加载, 失败截图看完整错误码摘要.
- 糖心 round 10 (2026-12-19, 0369ff9 真机 VLOG -1022 ATS拦截×36
  0s 全败): 真根因 — Info.plist NSAllowsArbitraryLoads 旁有
  NSAllowsArbitraryLoadsInMedia + NSAllowsLocalNetworking, iOS 10+
  有任一窄键在场就忽略 NSAllowsArbitraryLoads, ATS 全开, 所有
  http 明文 (splash IP:6868) 被系统 -1022 秒拦, 根本没出网;
  此前节点拒端口/直连/并发判断全错. i短剧 Info.plist 只有
  NSAllowsArbitraryLoads 一键所以同机能拉. Fix: 删 InMedia/
  LocalNetworking, 只留 NSAllowsArbitraryLoads (plist 内注释警告
  别加兄弟键). 播放器开机选线路卡住: 线路失败自动切只限
  AVToday, 开局缓冲无看门狗. Fix: 失败自动切未试兄弟线路全站
  生效 (同集数后缀才切, 不跳集), 开局缓冲 10s 未 bufferFinished
  自动切下一条, 每条只试一次. 糖心首页官方排列: 频道顺序现拉
  system/info movie_nav (关注剔除, 拉不到写死兜底同序
  精选1/最新2/原创4/网黄7/福利姬8/典藏20/AV9/国产21), 每频道
  navBlock 栏目顺序并行拉; 首页=精选栏目货架+其余频道入口货架
  (懒加载) 官方顺序; 分类=8 频道+各频道栏目 (频道·栏目名);
  栏目/频道翻页走官方 filter (tag_id/cat_id/home_id+order)
  search/movie 真分页 (云端实测精选首栏 total137/典藏兜底/
  国产兜底/作者栏均通); 典藏/国产 navBlock 只有广告块, 兜底
  filter 列表 (典藏 long+favorite, 国产 cat56+long+hot);
  VLOG 排序改官方 order=new, 单独站上下滑不变. 快照/栏目排序
  版本 official-v3→v4. Not compiled; device check: 糖心全片/
  VLOG 加载/首页频道顺序/栏目翻页/线路自动切.
- 糖心VLOG 界面错位 (2026-12-19, ebbe416 真机): 官方 VLOG 是
  竖向 PageView, 每页=全屏 body 高. PlayHub 页高取安全区
  GeometryReader proxy.size (扣顶栏+底栏), ScrollView 却
  ignoresSafeArea 全屏分页, 页高<视口高, 每滑一页错位累积.
  Fix: 页改 containerRelativeFrame([.horizontal,.vertical])
  与分页视口等高, 封面/播放器 max 填充裁剪, 底部信息
  padding 96→116 避悬浮底栏, 顶部标题加 8. Not compiled;
  device check: VLOG 上下滑每页严丝合缝/标题不压底栏.
- 线路竞速+1秒占位 (2026-12-19, c4b82a6 真机: 默认线路2 仍
  转圈, 线路1/2 快慢不定; 每站详情开局显示 00:01 空视频):
  1秒是 KSPlayer timemodel 未加载时 totalTime=1 占位值被直接
  显示. Fix: totalTime<=1 显示 --:--, 真时长到后正常显示.
  线路改自动测速竞速 (只糖心站, 其他站不动; 1秒占位 --:-- 同样只糖心): 默认线照常在播放器打开, 其余同集
  线路 (label 含线路, 画质档位不竞速) 并发探首帧 — HLS 拉
  playlist→首分片→Range 首字节, 直链 Range 首字节, 带播放
  同款 UA/Referer; 挑战线在默认线 bufferFinished 前先送达
  媒体字节即自动切过去 (8s 截止, 手动选线/默认先出画面/
  离页即取消竞速); 切后开局看门狗仍在, 赢家卡死可回退
  未试的默认线. Not compiled; device check: 糖心点视频自动
  选快线秒出/开局不再 00:01.
- 糖心封面全灰 (2026-12-19, 3ad12ac 真机首页封面全灰): 云端实测
  封面地址没变 (cloudfront .bnc), 解密没失效 (AES-128-ECB 解出
  1920x1080 JPEG, 无 UA/Referer 也 200, 无缩略图参数). 根因是
  每张封面 ~450KB, 首页几十张无并发上限同时下, 经设备代理互相
  饿死超时. Fix: BncCoverLoader 并发限 4 + 同 URL 去重 +
  解密缩略图磁盘缓存 (caches/bnc-cover-*.jpg) + 超时 20→30s.
  Not compiled; device check: 糖心首页封面逐张出图/二次进秒出.
