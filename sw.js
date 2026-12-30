// Версия подставляется автоматически из хеша index.html (GitHub Actions).
const CACHE = 'stopwatch-564caf12';
const ASSETS = [
  './',
  './index.html',
  './manifest.json',
  './icon-192.png',
  './icon-512.png',
  './icon-192-maskable.png',
  './icon-512-maskable.png',
  './favicon.png',
  './plate.webp',
  './digits.woff2'
];

// Тяжёлые файлы держим в отдельном кэше: имя не зависит от версии index.html,
// поэтому при каждой правке интерфейса они не перекачиваются заново.
// Меняем MEDIA вручную, только когда сам файл заменяется.
const MEDIA = 'stopwatch-media-v1';
const MEDIA_ASSETS = ['./boxer_bg.mp4'];

self.addEventListener('install', (e) => {
  // НЕ вызываем skipWaiting автоматически — ждём нажатия "Обновить"
  e.waitUntil(Promise.all([
    caches.open(CACHE).then((c) => c.addAll(ASSETS)),
    // сбой загрузки медиа не должен валить установку воркера
    caches.open(MEDIA).then((c) => Promise.all(
      MEDIA_ASSETS.map((u) => c.match(u).then((hit) => hit || c.add(u).catch(() => {})))
    ))
  ]));
});

self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((keys) =>
      Promise.all(keys.filter((k) => k !== CACHE && k !== MEDIA).map((k) => caches.delete(k)))
    ).then(() => self.clients.claim())
  );
});

// Кнопка "Обновить" присылает это сообщение -> новый воркер активируется
self.addEventListener('message', (e) => {
  if (e.data && e.data.type === 'SKIP_WAITING') self.skipWaiting();
});

self.addEventListener('fetch', (e) => {
  if (e.request.method !== 'GET') return;
  const req = e.request;
  const isHTML = req.mode === 'navigate' ||
                 (req.headers.get('accept') || '').includes('text/html');

  if (isHTML) {
    // HTML: сеть впереди, кэш — офлайн-резерв.
    // cache:'reload' обязателен: GitHub Pages отдаёт страницу с max-age,
    // и без него fetch вернёт копию из HTTP-кэша, а не свежую версию.
    e.respondWith(
      fetch(req, { cache: 'reload' }).then((res) => {
        const copy = res.clone();
        caches.open(CACHE).then((c) => c.put(req, copy));
        return res;
      }).catch(() => caches.match(req).then((c) => c || caches.match('./index.html')))
    );
  } else {
    // Остальное (иконки, манифест): кэш впереди
    e.respondWith(
      caches.match(req).then((cached) => cached || fetch(req))
    );
  }
});
