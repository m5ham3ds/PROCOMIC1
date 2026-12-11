// Reads one page slot of the reader: its image, or all image pieces laid out over a grid in percent of the page.
// `count` is the number of slots once the chapter's media has arrived; a slot not loaded yet is scrolled to.
(index) => {
    if (/\b5\d\d:/.test(document.title)) return { error: performance.timeOrigin };
    const fetched = performance
        .getEntriesByType('resource')
        .some((entry) => entry.name.includes('/chapter-deferred-media/') && entry.responseEnd > 0);
    const row = document.querySelector('[data-reader-image-row]');
    if (!row) {
        const challengeText = (document.body?.innerText || '').toLowerCase();
        if (/(تم رصد نشاط غير معتاد|زيارة مشبوهة|لا يمكنك إكمال القراءة من المتصفح كزائر|استكمل قراءة باقي الفصول عبر تطبيق|unusual activity|suspicious visit|continue reading.*official app)/i.test(challengeText)) {
            return { blocked: true };
        }
        return {};
    }
    const list = row.parentElement;
    // The reader's status row: its security check before the remaining pages, "loading the remaining pages" after,
    // with a reload button when that failed.
    const status = [...list.children].find((child) => !child.querySelector('img') && child.textContent.trim());
    if (!fetched) {
        if (!status || status.querySelector('button')) return {};
        status.scrollIntoView({ block: 'center' });
        return { check: true };
    }
    if (status) return status.querySelector('button') ? { error: performance.timeOrigin } : {};
    const count = list.children.length;
    const slot = list.children[index];
    if (!slot) return { count };

    // Opacity may be animated by the reader. It is not a reliable signal that a real page/slice should be omitted.
    // Use currentSrc so responsive/CDN-selected resources are reported exactly as the WebView loaded them.
    const images = [...slot.querySelectorAll('img')].filter((image) => {
        if (image.hasAttribute('srcset')) return false;
        const source = image.currentSrc || image.src;
        return /^https?:\/\/(?:[^/]+\.)*procomic\.im\/(i\/|chapters\/|api\/cdn-image\?)/i.test(source) &&
            image.checkVisibility({ visibilityProperty: true });
    });

    // The reader loads images lazily, as they come near the screen. Once it has assigned a real
    // CDN URL, return it immediately: Kotlin can share/wait for the WebView request or fetch the
    // image directly. Waiting for image.complete here would keep one page poller in front of all
    // other pages even though the viewport lock is otherwise short-lived.
    if (!images.length) {
        slot.scrollIntoView({ block: 'center' });
        return { count };
    }

    // Some pages are split vertically (top only), others horizontally or in a grid (left/top).
    // Detect either axis so vertically stacked pieces are not mistaken for a single full-page image.
    const pieces = images.filter((image) => image.style.left !== '' || image.style.top !== '');
    if (!pieces.length) return { count, origin: location.origin, url: images[0].currentSrc || images[0].src };

    return {
        count,
        origin: location.origin,
        pieces: pieces.map((piece) => ({
            url: piece.currentSrc || piece.src,
            left: parseFloat(piece.style.left || '0%') / 100,
            top: parseFloat(piece.style.top || '0%') / 100,
            width: parseFloat(piece.style.width) / 100,
            height: parseFloat(piece.style.height) / 100,
        })),
    };
}
