import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import test, { after, before } from 'node:test';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright-core';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const FRONTEND_DIR = path.resolve(__dirname, '..');
const DIST_INDEX = path.join(FRONTEND_DIR, 'dist', 'index.html');
const VITE_BIN = path.join(FRONTEND_DIR, 'node_modules', 'vite', 'bin', 'vite.js');
const SCREENSHOT_DIR = process.env.VISUAL_SCREENSHOT_DIR
    ? path.resolve(process.env.VISUAL_SCREENSHOT_DIR)
    : null;

const CANDIDATE_BROWSERS = [
    process.env.CHROME_BIN,
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium',
    '/usr/bin/chromium-browser',
].filter(Boolean);

function findBrowserExecutable() {
    for (const candidate of CANDIDATE_BROWSERS) {
        if (fs.existsSync(candidate)) {
            return candidate;
        }
    }
    return null;
}

function getFreePort() {
    return new Promise((resolve, reject) => {
        const server = net.createServer();
        server.unref();
        server.on('error', reject);
        server.listen(0, '127.0.0.1', () => {
            const addr = server.address();
            const port = typeof addr === 'object' && addr ? addr.port : 4179;
            server.close((err) => (err ? reject(err) : resolve(port)));
        });
    });
}

async function waitForServer(url, timeoutMs = 30000) {
    const start = Date.now();
    while (Date.now() - start < timeoutMs) {
        try {
            const res = await fetch(url);
            if (res.ok) return;
        } catch {
            // Servidor aún iniciando
        }
        await new Promise((r) => setTimeout(r, 150));
    }
    throw new Error(`El servidor Vite preview no respondió a tiempo en ${url}`);
}

async function ensureDistBuild() {
    if (fs.existsSync(DIST_INDEX)) return;
    execFileSync(process.execPath, [VITE_BIN, 'build'], {
        cwd: FRONTEND_DIR,
        stdio: 'inherit',
    });
}

async function maybeScreenshot(page, fileName, fullPage = true) {
    if (!SCREENSHOT_DIR) return;
    fs.mkdirSync(SCREENSHOT_DIR, { recursive: true });
    await page.screenshot({
        path: path.join(SCREENSHOT_DIR, fileName),
        fullPage,
    });
}

async function assertNoHorizontalOverflow(page, label) {
    const metrics = await page.evaluate(() => {
        const doc = document.documentElement;
        const chatArea = document.querySelector('.chat-area');
        return {
            innerWidth: window.innerWidth,
            docScrollWidth: doc.scrollWidth,
            chatClientWidth: chatArea ? chatArea.clientWidth : null,
            chatScrollWidth: chatArea ? chatArea.scrollWidth : null,
        };
    });
    assert.ok(
        metrics.docScrollWidth <= metrics.innerWidth + 1,
        `${label}: desborde horizontal global (scrollWidth=${metrics.docScrollWidth}, innerWidth=${metrics.innerWidth})`
    );
    if (metrics.chatClientWidth !== null && metrics.chatScrollWidth !== null) {
        assert.ok(
            metrics.chatScrollWidth <= metrics.chatClientWidth + 1,
            `${label}: desborde horizontal interno en .chat-area (scrollWidth=${metrics.chatScrollWidth}, clientWidth=${metrics.chatClientWidth})`
        );
    }
}

async function ensureTheme(page, expectedTheme) {
    const current = await page.evaluate(() => document.documentElement.getAttribute('data-theme'));
    if (current !== expectedTheme) {
        await page.locator('button[title="Cambiar Modo Claro/Oscuro"]').click();
        await page.waitForFunction(
            (target) => document.documentElement.getAttribute('data-theme') === target,
            expectedTheme
        );
        await page.waitForTimeout(220);
    }
}

async function scrollChatAreaToBottom(page) {
    await page.evaluate(() => {
        const area = document.querySelector('.chat-area');
        if (area) {
            area.scrollTop = area.scrollHeight;
        }
    });
    await page.waitForTimeout(100);
}

const BROWSER_PATH = findBrowserExecutable();
let previewProcess = null;
let browser = null;
let baseUrl = '';

before(async () => {
    if (!BROWSER_PATH) return;

    await ensureDistBuild();
    const port = await getFreePort();
    baseUrl = `http://127.0.0.1:${port}`;

    previewProcess = spawn(
        process.execPath,
        [VITE_BIN, 'preview', '--host', '127.0.0.1', '--port', String(port), '--strictPort'],
        {
            cwd: FRONTEND_DIR,
            stdio: 'ignore',
        }
    );

    await waitForServer(`${baseUrl}/auth`);
    browser = await chromium.launch({
        executablePath: BROWSER_PATH,
        headless: true,
        args: ['--no-sandbox', '--disable-gpu'],
    });
});

after(async () => {
    if (browser) {
        await browser.close().catch(() => {});
    }
    if (previewProcess && !previewProcess.killed) {
        previewProcess.kill();
    }
});

test('PC (1280x800): /auth?ref=DEMO2026 autocompleta, permite quitar/editar y respeta oscuro/claro sin desbordes', async (t) => {
    if (!browser) {
        t.skip('No hay Chrome/Edge local disponible en este entorno (p. ej. contenedor Alpine CI).');
        return;
    }

    const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await context.newPage();
    const pageErrors = [];
    page.on('pageerror', (err) => pageErrors.push(err.message));

    try {
        await page.goto(`${baseUrl}/auth?ref=DEMO2026`, { waitUntil: 'networkidle' });

        await page.locator('#registro-container').waitFor({ state: 'visible' });
        const refInput = page.locator('#auth-reg-ref');
        assert.equal(await refInput.inputValue(), 'DEMO2026');

        await ensureTheme(page, 'dark');
        await assertNoHorizontalOverflow(page, 'PC /auth oscuro');
        await maybeScreenshot(page, 'visual-auth-desktop.png');

        await ensureTheme(page, 'light');
        await assertNoHorizontalOverflow(page, 'PC /auth claro');

        await page.locator('.auth-clear-ref-btn').click();
        assert.equal(await refInput.inputValue(), '');

        await refInput.fill('MANUAL99');
        assert.equal(await refInput.inputValue(), 'MANUAL99');

        assert.deepEqual(pageErrors, [], `Errores JS inesperados: ${pageErrors.join('; ')}`);
    } finally {
        await context.close();
    }
});

test('PC (1280x800): Vista Previa en /referidos muestra métricas, mensaje corto, split de comisión y modal en oscuro/claro', async (t) => {
    if (!browser) {
        t.skip('No hay Chrome/Edge local disponible en este entorno.');
        return;
    }

    const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const page = await context.newPage();
    const pageErrors = [];
    page.on('pageerror', (err) => pageErrors.push(err.message));

    try {
        await page.goto(`${baseUrl}/auth`, { waitUntil: 'networkidle' });
        await page.locator('.auth-preview-btn').click();
        await page.locator('.preview-mode-banner').waitFor({ state: 'visible' });
        await assertNoHorizontalOverflow(page, 'PC vista previa /chat');

        await page.locator('.sidebar .channel', { hasText: 'Referidos' }).click();
        await page.locator('.referidos-container').waitFor({ state: 'visible' });

        const statCards = await page.locator('.referidos-stat-card').count();
        assert.equal(statCards, 4);

        const bodyText = await page.locator('.referidos-container').innerText();
        assert.match(bodyText, /@CamilaArena_Demo/);
        assert.match(bodyText, /DEMO2026/);
        assert.match(bodyText, /\/auth\?ref=DEMO2026/);
        assert.match(bodyText, /@Valquiria_Demo/);
        assert.match(bodyText, /@Montapuercos_Demo/);
        assert.match(bodyText, /@Arqueras_Demo/);

        await page.locator('button.referidos-preset-chip', { hasText: /^50%$/ }).click();
        const splitText = await page.locator('.referidos-split-preview').innerText();
        assert.match(splitText, /\$50/);

        const msgBox = page.locator('#ref-short-msg');
        await msgBox.fill('Únete hoy con mi código especial:');
        const previewMsg = await page.locator('.referidos-msg-preview').innerText();
        assert.match(previewMsg, /Únete hoy con mi código especial:/);
        assert.match(previewMsg, /\/auth\?ref=DEMO2026/);

        await ensureTheme(page, 'dark');
        await assertNoHorizontalOverflow(page, 'PC /referidos oscuro');
        await maybeScreenshot(page, 'visual-referidos-desktop-dark.png');

        await scrollChatAreaToBottom(page);
        await maybeScreenshot(page, 'visual-referidos-desktop-list-dark.png');

        await ensureTheme(page, 'light');
        await assertNoHorizontalOverflow(page, 'PC /referidos claro (lista)');
        await page.evaluate(() => {
            const area = document.querySelector('.chat-area');
            if (area) area.scrollTop = 0;
        });
        await page.waitForTimeout(100);
        await assertNoHorizontalOverflow(page, 'PC /referidos claro');
        await maybeScreenshot(page, 'visual-referidos-desktop-light.png');

        await page.locator('button[type="submit"]', { hasText: 'Guardar configuración' }).click();
        await page.locator('.preview-auth-modal').waitFor({ state: 'visible' });
        await page.locator('.preview-auth-modal button', { hasText: 'Seguir viendo' }).click();
        await page.locator('.preview-auth-modal').waitFor({ state: 'hidden' });

        assert.deepEqual(pageErrors, [], `Errores JS inesperados: ${pageErrors.join('; ')}`);
    } finally {
        await context.close();
    }
});

test('Celular (390x844): /auth?ref=DEMO2026 y /referidos (menú ☰) se adaptan en oscuro/claro sin desbordes', async (t) => {
    if (!browser) {
        t.skip('No hay Chrome/Edge local disponible en este entorno.');
        return;
    }

    const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const page = await context.newPage();
    const pageErrors = [];
    page.on('pageerror', (err) => pageErrors.push(err.message));

    try {
        await page.goto(`${baseUrl}/auth?ref=DEMO2026`, { waitUntil: 'networkidle' });
        await page.locator('#registro-container').waitFor({ state: 'visible' });
        assert.equal(await page.locator('#auth-reg-ref').inputValue(), 'DEMO2026');

        await ensureTheme(page, 'dark');
        await assertNoHorizontalOverflow(page, 'Celular /auth oscuro');
        await maybeScreenshot(page, 'visual-auth-mobile.png');

        await page.locator('.auth-preview-btn').click();
        await page.locator('.preview-mode-banner').waitFor({ state: 'visible' });

        await page.locator('button.mobile-menu-btn').click();
        await page.locator('.sidebar.open .channel', { hasText: 'Referidos' }).click();
        await page.locator('.referidos-container').waitFor({ state: 'visible' });

        await ensureTheme(page, 'dark');
        await assertNoHorizontalOverflow(page, 'Celular /referidos oscuro');
        await maybeScreenshot(page, 'visual-referidos-mobile-dark.png');

        await scrollChatAreaToBottom(page);
        await maybeScreenshot(page, 'visual-referidos-mobile-list-dark.png');

        await page.evaluate(() => {
            const area = document.querySelector('.chat-area');
            if (area) area.scrollTop = 0;
        });
        await ensureTheme(page, 'light');
        await assertNoHorizontalOverflow(page, 'Celular /referidos claro');
        await maybeScreenshot(page, 'visual-referidos-mobile-light.png');

        assert.deepEqual(pageErrors, [], `Errores JS inesperados: ${pageErrors.join('; ')}`);
    } finally {
        await context.close();
    }
});

test('PC (1280x800) y Celular (390x844): Vista Previa /match valida matchmaking justo, sala privada, redirección 5s y resultado API sin errores ni desbordes', async (t) => {
    if (!browser) {
        t.skip('No hay Chrome/Edge local disponible en este entorno.');
        return;
    }

    for (const cfg of [
        { name: 'PC', viewport: { width: 1280, height: 800 }, mobile: false },
        { name: 'Celular', viewport: { width: 390, height: 844 }, mobile: true }
    ]) {
        const context = await browser.newContext({ viewport: cfg.viewport });
        const page = await context.newPage();
        const pageErrors = [];
        page.on('pageerror', (err) => pageErrors.push(err.message));

        try {
            await page.goto(`${baseUrl}/auth`, { waitUntil: 'networkidle' });
            await page.locator('.auth-preview-btn').click();
            await page.locator('.preview-mode-banner').waitFor({ state: 'visible' });

            if (cfg.mobile) {
                await page.locator('button.mobile-menu-btn').click();
                await page.locator('.sidebar.open .channel', { hasText: 'Jugar' }).click();
            } else {
                await page.locator('.sidebar .channel', { hasText: 'Jugar' }).click();
            }

            await page.locator('.match-container').waitFor({ state: 'visible' });
            await page.locator('.fair-matchmaking-panel').waitFor({ state: 'visible' });

            // 1. Buscar partida: 3 casos reales de matchmaking justo
            assert.equal(await page.locator('.mm-search-item').count(), 3);

            const itemRey = page.locator('.mm-search-item', { hasText: 'ReyAzul_Demo' });
            assert.match(await itemRey.innerText(), /Nivel competitivo similar al tuyo/);
            assert.equal(await itemRey.locator('.mm-challenge-btn').isDisabled(), false);

            const itemCampeon = page.locator('.mm-search-item', { hasText: 'CampeonArena_Demo' });
            assert.match(await itemCampeon.innerText(), /CampeonArena_Demo está 2 rangos por encima de ti/);
            assert.equal(await itemCampeon.locator('.mm-challenge-btn').isDisabled(), false);

            const itemMontapuercos = page.locator('.mm-search-item', { hasText: 'Montapuercos_Demo' });
            const textoMontapuercos = await itemMontapuercos.innerText();
            assert.match(textoMontapuercos, /Estás 2 rangos por encima de Montapuercos_Demo/);
            assert.match(textoMontapuercos, /🔒 Se habilitará en 1:15/);
            const btnMontapuercos = itemMontapuercos.locator('.mm-challenge-btn');
            assert.equal(await btnMontapuercos.isDisabled(), true);
            assert.match(await btnMontapuercos.innerText(), /⏳ En 1:15/);

            await page.locator('.mm-header-level').click();
            await page.locator('.mm-header-vars-panel').waitFor({ state: 'visible' });

            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match buscar oscuro`);
            await maybeScreenshot(page, `visual-match-buscar-${cfg.name.toLowerCase()}-dark.png`);
            await page.locator('.fair-matchmaking-panel').scrollIntoViewIfNeeded();
            await maybeScreenshot(page, `visual-match-cards-${cfg.name.toLowerCase()}-dark.png`);

            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match buscar claro`);
            await maybeScreenshot(page, `visual-match-cards-${cfg.name.toLowerCase()}-light.png`);
            await page.evaluate(() => {
                const container = document.querySelector('.match-container');
                if (container) container.scrollTop = 0;
            });
            await maybeScreenshot(page, `visual-match-buscar-${cfg.name.toLowerCase()}-light.png`);

            // Confirmación previa al desafiar a un buscador superior
            let mensajeDialogo = '';
            page.once('dialog', async (dialog) => {
                mensajeDialogo = dialog.message();
                await dialog.accept();
            });
            await itemCampeon.locator('.mm-challenge-btn').click();
            await page.locator('.preview-auth-modal').waitFor({ state: 'visible' });
            assert.match(mensajeDialogo, /CampeonArena_Demo está por encima de tu nivel/);
            assert.match(await page.locator('.preview-auth-modal').innerText(), /desafiar a un rival de nivel superior/);
            await page.locator('.preview-auth-modal button', { hasText: 'Seguir viendo' }).click();
            await page.locator('.preview-auth-modal').waitFor({ state: 'hidden' });

            // 2. Sala privada: monto exacto ComisionService y Discord visible
            await page.locator('.match-preview-tab', { hasText: 'Sala privada' }).click();
            await page.locator('.view-private').waitFor({ state: 'visible' });
            const textoSala = await page.locator('.view-private').innerText();
            assert.match(textoSala, /Si ganas recibes: \$8\.167 \(ejemplo\)/);
            assert.match(textoSala, /🔗 Vincular Discord/);
            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match sala oscuro`);
            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match sala claro`);

            // 3. Partida en curso: banner de redirección de 5s
            await page.locator('.match-preview-tab', { hasText: 'Partida en curso' }).click();
            await page.locator('.clash-redirect-banner').waitFor({ state: 'visible' });

            const bannerText = await page.locator('.clash-redirect-banner').innerText();
            assert.match(bannerText, /buscando tu batalla en la API/i);
            assert.match(bannerText, /5s/);
            const href = await page.locator('.clash-open-link-btn').getAttribute('href');
            assert.equal(href, 'https://link.clashroyale.com');

            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match en_curso oscuro`);
            await maybeScreenshot(page, `visual-match-redirect-${cfg.name.toLowerCase()}-dark.png`);

            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match en_curso claro`);
            await maybeScreenshot(page, `visual-match-redirect-${cfg.name.toLowerCase()}-light.png`);

            // 4. Resultado API: victoria de ejemplo y botón Volver
            await page.locator('.match-preview-tab', { hasText: 'Resultado API' }).click();
            await page.locator('.api-result-display').waitFor({ state: 'visible' });
            assert.match(await page.locator('.api-result-display').innerText(), /🏆 ¡GANASTE! \+\$8[.,]?167/);

            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match resultado oscuro`);
            await maybeScreenshot(page, `visual-match-resultado-${cfg.name.toLowerCase()}-dark.png`);

            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /match resultado claro`);
            await maybeScreenshot(page, `visual-match-resultado-${cfg.name.toLowerCase()}-light.png`);

            await page.locator('.result-back-btn').click();
            await page.locator('.fair-matchmaking-panel').waitFor({ state: 'visible' });

            assert.deepEqual(pageErrors, [], `Errores JS inesperados (${cfg.name}): ${pageErrors.join('; ')}`);
        } finally {
            await context.close();
        }
    }
});

test('PC (1280x800) y Celular (390x844): Vista Previa /chat y /chatbot muestran separadores de día (Ayer/Hoy) sin errores ni desbordes', async (t) => {
    if (!browser) {
        t.skip('No hay Chrome/Edge local disponible en este entorno.');
        return;
    }

    for (const cfg of [
        { name: 'PC', viewport: { width: 1280, height: 800 }, mobile: false },
        { name: 'Celular', viewport: { width: 390, height: 844 }, mobile: true }
    ]) {
        const context = await browser.newContext({ viewport: cfg.viewport });
        const page = await context.newPage();
        const pageErrors = [];
        page.on('pageerror', (err) => pageErrors.push(err.message));

        try {
            await page.goto(`${baseUrl}/auth`, { waitUntil: 'networkidle' });
            await page.locator('.auth-preview-btn').click();
            await page.locator('.preview-mode-banner').waitFor({ state: 'visible' });
            await page.locator('.chat-container').waitFor({ state: 'visible' });

            const verificarSeparadoresAyerYHoy = async (etiqueta) => {
                const badges = await page.locator('.chat-day-divider-badge').allInnerTexts();
                assert.ok(badges.includes('Ayer'), `${etiqueta}: falta separador 'Ayer' (vistos: ${badges.join(', ')})`);
                assert.ok(badges.includes('Hoy'), `${etiqueta}: falta separador 'Hoy' (vistos: ${badges.join(', ')})`);
            };

            await verificarSeparadoresAyerYHoy(`${cfg.name} /chat General`);
            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /chat oscuro`);
            await maybeScreenshot(page, `visual-chat-dias-${cfg.name.toLowerCase()}-dark.png`);

            for (const canalLabel of ['📢 Anuncios', '⚔️ Clash', '📜 Registro', '🧾 Pagos']) {
                await page.locator('.chat-tab', { hasText: canalLabel }).click();
                await verificarSeparadoresAyerYHoy(`${cfg.name} /chat ${canalLabel}`);
                await assertNoHorizontalOverflow(page, `${cfg.name} /chat ${canalLabel}`);
            }

            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /chat claro`);
            await maybeScreenshot(page, `visual-chat-pagos-${cfg.name.toLowerCase()}-light.png`);

            if (cfg.mobile) {
                await page.locator('button.mobile-menu-btn').click();
                await page.locator('.sidebar.open .channel', { hasText: 'Asistente' }).click();
            } else {
                await page.locator('.sidebar .channel', { hasText: 'Asistente' }).click();
            }
            await page.locator('.chatbot-header').waitFor({ state: 'visible' });
            await verificarSeparadoresAyerYHoy(`${cfg.name} /chatbot`);

            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /chatbot oscuro`);
            await maybeScreenshot(page, `visual-chatbot-dias-${cfg.name.toLowerCase()}-dark.png`);

            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /chatbot claro`);
            await maybeScreenshot(page, `visual-chatbot-dias-${cfg.name.toLowerCase()}-light.png`);

            assert.deepEqual(pageErrors, [], `Errores JS inesperados (${cfg.name}): ${pageErrors.join('; ')}`);
        } finally {
            await context.close();
        }
    }
});

test('PC (1280x800) y Celular (390x844): Vista Previa /finance muestra Llave Bre-B (3126655995) y nombre/apellido sin desbordes', async (t) => {
    if (!browser) {
        t.skip('No hay Chrome/Edge local disponible en este entorno.');
        return;
    }

    for (const cfg of [
        { name: 'PC', viewport: { width: 1280, height: 800 }, mobile: false },
        { name: 'Celular', viewport: { width: 390, height: 844 }, mobile: true }
    ]) {
        const context = await browser.newContext({ viewport: cfg.viewport });
        const page = await context.newPage();
        const pageErrors = [];
        page.on('pageerror', (err) => pageErrors.push(err.message));

        try {
            await page.goto(`${baseUrl}/auth`, { waitUntil: 'networkidle' });
            await page.locator('.auth-preview-btn').click();
            await page.locator('.preview-mode-banner').waitFor({ state: 'visible' });

            if (cfg.mobile) {
                await page.locator('button.mobile-menu-btn').click();
                await page.locator('.sidebar.open .finance-btn', { hasText: 'Finanzas / Movimientos' }).click();
            } else {
                await page.locator('.sidebar .finance-btn', { hasText: 'Finanzas / Movimientos' }).click();
            }

            await page.locator('.finance-container').waitFor({ state: 'visible' });
            await page.locator('.nequi-targets-list').waitFor({ state: 'visible' });
            if (cfg.mobile) {
                await page.locator('.mobile-overlay').waitFor({ state: 'hidden' });
            }
            await page.waitForTimeout(350);

            const targetText = await page.locator('.nequi-targets-list').innerText();
            assert.match(targetText, /3126655995/);
            const refInput = page.locator('input[placeholder="Nombre o apellido de quien envía"]');
            await refInput.waitFor({ state: 'visible' });

            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /finance Bre-B oscuro`);
            await maybeScreenshot(page, `visual-finance-breb-${cfg.name.toLowerCase()}-dark.png`);

            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /finance Bre-B claro`);
            await maybeScreenshot(page, `visual-finance-breb-${cfg.name.toLowerCase()}-light.png`);

            assert.deepEqual(pageErrors, [], `Errores JS inesperados (${cfg.name}): ${pageErrors.join('; ')}`);
        } finally {
            await context.close();
        }
    }
});

test('PC y celular: Admin de pruebas permite simular Bre-B y previsualizar la distribución sin correo externo', async (t) => {
    if (!browser) {
        t.skip('No hay Chrome/Edge local disponible en este entorno.');
        return;
    }

    for (const cfg of [
        { name: 'PC', viewport: { width: 1280, height: 800 } },
        { name: 'Celular', viewport: { width: 390, height: 844 } }
    ]) {
        const context = await browser.newContext({ viewport: cfg.viewport });
        const page = await context.newPage();
        const pageErrors = [];
        page.on('pageerror', (err) => pageErrors.push(err.message));
        page.on('dialog', (dialog) => dialog.accept());

        await page.route('**/api/**', async (route) => {
            const pathname = new URL(route.request().url()).pathname;
            let data = { success: true };

            if (pathname === '/api/session') {
                data = { user: {
                    id: 1,
                    username: 'AdminQA',
                    tipo_suscripcion: 'admin',
                    zona_admin: 'prueba',
                    zona_activa: 'prueba',
                    en_zona_pruebas: true,
                    saldo: 0
                } };
            } else if (pathname === '/api/admin/transactions') {
                data = { success: true, transacciones: [] };
            } else if (pathname === '/api/admin/disputes' || pathname === '/api/admin/disputes/resolved') {
                data = { success: true, disputas: [] };
            } else if (pathname === '/api/admin/movements') {
                data = { success: true, movimientos: [{
                    id: 'tx-91',
                    transaccionId: 91,
                    categoriaMovimiento: 'recarga',
                    metodo: 'breb_nequi',
                    estado: 'pendiente',
                    estadoVisual: 'pendiente',
                    estadoTexto: 'Pendiente',
                    puedeProcesar: true,
                    usuarioId: 9,
                    usuario: 'JugadorQA',
                    titulo: 'Recarga pendiente de @JugadorQA',
                    origen: 'Llave Bre-B · @JugadorQA',
                    detalle: 'Titular: Luis',
                    fecha: new Date().toISOString(),
                    signo: '+',
                    monto: 6400
                }], resumen: { pendientesAccionCount: 1 } };
            } else if (pathname === '/api/admin/test-zone') {
                data = { success: true, disponible: true, zonaActiva: 'prueba', enZonaPruebas: true, usuarios: [], resumen: {} };
            } else if (pathname === '/api/admin/stats') {
                data = {
                    success: true,
                    esModerador: false,
                    zonaActiva: 'prueba',
                    enZonaPruebas: true,
                    zonaPruebasDisponible: true,
                    gananciaTotalConReferidosAdmin: 5000,
                    gananciaDisponibleAdmin: 5000,
                    gananciaRetiradaAdmin: 0,
                    gananciaAdminReferidos: 0,
                    resumenReferidos: {},
                    desglose: { ganancia: 5000 },
                    usuarios: []
                };
            } else if (pathname === '/api/comisiones/distribucion') {
                data = { success: true, distribucion: { ganancia: 25 }, activas: {} };
            } else if (pathname === '/api/admin/profit/withdrawals') {
                data = { success: true, retiros: [] };
            } else if (pathname === '/api/admin/test-zone/breb/simulate') {
                data = { success: true, simuladoEnPruebas: true, acreditada: true, message: 'Correo Bre-B simulado: saldo de prueba actualizado.' };
            } else if (pathname === '/api/admin/distributions/send-email') {
                data = {
                    success: true,
                    simuladoEnPruebas: true,
                    message: 'Vista previa generada. No se envió ningún correo.',
                    previsualizacion: 'Saldo jugadores (Admin): $10.000\nGanancia Admin disponible (actual): $5.000'
                };
            }

            await route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify(data)
            });
        });

        try {
            await page.goto(`${baseUrl}/admin`, { waitUntil: 'networkidle' });
            await page.locator('.admin-header h2').waitFor({ state: 'visible' });
            await page.locator('.admin-tab', { hasText: 'Movimientos' }).click();
            await page.locator('.admin-test-finance-note').waitFor({ state: 'visible' });
            const botonSimular = page.getByRole('button', { name: /Simular correo Bre-B/ });
            await botonSimular.waitFor({ state: 'visible' });
            await botonSimular.scrollIntoViewIfNeeded();

            await ensureTheme(page, 'dark');
            await assertNoHorizontalOverflow(page, `${cfg.name} /admin prueba oscuro`);
            await maybeScreenshot(page, `visual-admin-pruebas-${cfg.name.toLowerCase()}-dark.png`);

            await page.getByRole('button', { name: /Simular correo Bre-B/ }).click();
            await page.getByText('Correo Bre-B simulado: saldo de prueba actualizado.').waitFor({ state: 'visible' });
            await page.locator('.admin-tab', { hasText: 'Finanzas' }).click();
            await page.getByRole('button', { name: /Previsualizar distribución de prueba/ }).click();
            await page.locator('.admin-distribution-preview').waitFor({ state: 'visible' });

            await ensureTheme(page, 'light');
            await assertNoHorizontalOverflow(page, `${cfg.name} /admin prueba claro`);
            await maybeScreenshot(page, `visual-admin-pruebas-${cfg.name.toLowerCase()}-light.png`);
            assert.deepEqual(pageErrors, [], `Errores JS inesperados (${cfg.name}): ${pageErrors.join('; ')}`);
        } finally {
            await context.close();
        }
    }
});
