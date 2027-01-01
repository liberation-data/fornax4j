/**
 * What the page is given for each answer GitHub can give at build time: a public repository with installers, a private
 * one, no release, a release without installers, and no GitHub at all. Run with `npm test` (node:test; Node strips the
 * types). Each test imports github.ts afresh, since it asks GitHub once per build and keeps the answer.
 */
import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';

const realFetch = globalThis.fetch;
afterEach(() => {
    globalThis.fetch = realFetch;
    delete process.env.GITHUB_TOKEN;
});

let fresh = 0;
const load = (): Promise<typeof import('./github.ts')> => import(`./github.ts?fresh=${fresh++}`);

/** GitHub's API as `routes` (path to status and JSON body) answers it, recording each path asked for and its headers. */
const github = (routes: Record<string, [number, unknown]>) => {
    const asked: { path: string; headers: Record<string, string> }[] = [];
    globalThis.fetch = (async (input: string | URL, init?: RequestInit) => {
        const path = String(input).replace('https://api.github.com/', '');
        asked.push({ path, headers: (init?.headers ?? {}) as Record<string, string> });
        const [status, body] = routes[path] ?? [404, { message: 'Not Found' }];
        return new Response(JSON.stringify(body), { status });
    }) as typeof fetch;
    return asked;
};

const asset = (name: string, size = 123_400_000) => ({ name, size, browser_download_url: `https://example.test/${name}` });
const PUBLIC = [200, { private: false, stargazers_count: 42 }] as [number, unknown];

test('a public repository with a release offers each platform its installer', async () => {
    github({
        'repos/liberation-data/fornax-studio': PUBLIC,
        'repos/liberation-data/fornax-studio/releases/latest': [200, {
            tag_name: 'v0.3.1',
            html_url: 'https://github.com/liberation-data/fornax-studio/releases/tag/v0.3.1',
            assets: [asset('fornax-studio-mac-arm64.dmg'), asset('fornax-studio-mac-x64.dmg'), asset('fornax-studio.deb'), asset('fornax-studio.rpm'), asset('latest.yml')],
        }],
    });
    const { studioRelease } = await load();
    const studio = await studioRelease();
    assert.equal(studio?.version, '0.3.1');
    assert.equal(studio?.mac.appleSilicon?.url, 'https://example.test/fornax-studio-mac-arm64.dmg');
    assert.equal('intel' in (studio?.mac ?? {}), false, 'an x64 dmg is not offered: no Intel Macs (#123)');
    assert.equal(studio?.mac.appleSilicon?.size, '123 MB');
    assert.deepEqual(studio?.linux.map((d) => d.label), ['Debian / Ubuntu', 'Fedora / RHEL']);
});

test('a private repository offers nothing, and its releases are never asked for', async () => {
    const asked = github({ 'repos/liberation-data/fornax-studio': [200, { private: true }] });
    const { studioRelease, studioRepoPublic } = await load();
    assert.equal(await studioRepoPublic(), false);
    assert.equal(await studioRelease(), undefined);
    assert.ok(!asked.some((it) => it.path.includes('releases')));
});

test('a private repository this build cannot see (GitHub answers 404) offers nothing', async () => {
    const asked = github({});
    const { studioRelease, studioRepoPublic } = await load();
    assert.equal(await studioRepoPublic(), false);
    assert.equal(await studioRelease(), undefined);
    assert.ok(!asked.some((it) => it.path.includes('releases')));
});

test('a public repository with no release yet offers nothing', async () => {
    github({ 'repos/liberation-data/fornax-studio': PUBLIC });
    const { studioRelease, studioRepoPublic } = await load();
    assert.equal(await studioRepoPublic(), true);
    assert.equal(await studioRelease(), undefined);
});

test('a release without an installer for any platform offers nothing', async () => {
    github({
        'repos/liberation-data/fornax-studio': PUBLIC,
        'repos/liberation-data/fornax-studio/releases/latest': [200, { tag_name: 'v0.3.1', html_url: 'https://example.test/', assets: [asset('source.zip')] }],
    });
    const { studioRelease } = await load();
    assert.equal(await studioRelease(), undefined);
});

test('a release whose only installer is an Intel dmg offers nothing: no Intel Macs (#123)', async () => {
    github({
        'repos/liberation-data/fornax-studio': PUBLIC,
        'repos/liberation-data/fornax-studio/releases/latest': [200, { tag_name: 'v0.3.1', html_url: 'https://example.test/', assets: [asset('fornax-studio-mac-x64.dmg')] }],
    });
    const { studioRelease } = await load();
    assert.equal(await studioRelease(), undefined);
});

test('a release GitHub answers without a tag or a page offers nothing', async () => {
    for (const release of [{ html_url: 'https://example.test/' }, { tag_name: 'v0.3.1' }]) {
        github({
            'repos/liberation-data/fornax-studio': PUBLIC,
            'repos/liberation-data/fornax-studio/releases/latest': [200, { ...release, assets: [asset('fornax-studio.rpm')] }],
        });
        const { studioRelease } = await load();
        assert.equal(await studioRelease(), undefined);
    }
});

test('a release with only a Linux installer offers no Mac download', async () => {
    github({
        'repos/liberation-data/fornax-studio': PUBLIC,
        'repos/liberation-data/fornax-studio/releases/latest': [200, { tag_name: '0.3.1', html_url: 'https://example.test/', assets: [asset('fornax-studio.rpm')] }],
    });
    const { studioRelease } = await load();
    const studio = await studioRelease();
    assert.equal(studio?.version, '0.3.1');
    assert.deepEqual(studio?.mac, { appleSilicon: undefined });
    assert.deepEqual(studio?.linux.map((d) => d.label), ['Fedora / RHEL']);
});

test('with GitHub out of reach the page gets no release, no Studio link and no star counts', async () => {
    globalThis.fetch = (async () => {
        throw new TypeError('fetch failed');
    }) as typeof fetch;
    const { repoStars, studioRelease, studioRepoPublic } = await load();
    assert.equal(await studioRepoPublic(), false);
    assert.equal(await studioRelease(), undefined);
    assert.equal(await repoStars('liberation-data/fornax4j'), undefined);
});

test('star counts are what GitHub says, and none when it answers with an error', async () => {
    github({ 'repos/liberation-data/fornax4j': PUBLIC });
    const { repoStars } = await load();
    assert.equal(await repoStars('liberation-data/fornax4j'), 42);
    assert.equal(await repoStars('liberation-data/missing'), undefined);
});

test('a repo\'s star count is asked for once, however many pages and parts of a page show it', async () => {
    const asked = github({ 'repos/liberation-data/fornax4j': PUBLIC, 'repos/liberation-data/fornax-studio': PUBLIC });
    const { repoStars } = await load();
    await Promise.all([repoStars('liberation-data/fornax4j'), repoStars('liberation-data/fornax4j')]);
    assert.equal(await repoStars('liberation-data/fornax4j'), 42);
    assert.equal(await repoStars('liberation-data/fornax-studio'), 42);
    assert.deepEqual(asked.map((it) => it.path), ['repos/liberation-data/fornax4j', 'repos/liberation-data/fornax-studio']);
});

test('GITHUB_TOKEN, where it is set, goes with every request', async () => {
    process.env.GITHUB_TOKEN = 'secret';
    const asked = github({ 'repos/liberation-data/fornax-studio': [200, { private: true }] });
    const { studioRepoPublic } = await load();
    await studioRepoPublic();
    assert.equal(asked[0].headers.Authorization, 'Bearer secret');
});

const CLI = 'repos/liberation-data/fornax4j/releases/latest';
const cliBody = { tag_name: 'v0.3.2', html_url: 'https://example.test/r', assets: [asset('fornax-cli-0.3.2-linux-x86_64-vulkan.zip'), asset('SHA256SUMS')] };

test('the fornax command has its latest release\'s version, asked for once', async () => {
    const asked = github({ [CLI]: [200, cliBody] });
    const { cliRelease } = await load();
    assert.deepEqual(await cliRelease(), { version: '0.3.2', url: 'https://example.test/r' });
    await cliRelease();
    assert.equal(asked.length, 1);
});

test('the fornax command has no version without its zips, its tag or its page, or if GitHub fails', async () => {
    for (const body of [{ ...cliBody, assets: [asset('SHA256SUMS')] }, { ...cliBody, assets: undefined }, { ...cliBody, tag_name: undefined }, { ...cliBody, html_url: undefined }]) {
        github({ [CLI]: [200, body] });
        assert.equal(await (await load()).cliRelease(), undefined);
    }
    github({ [CLI]: [500, {}] });
    assert.equal(await (await load()).cliRelease(), undefined);
});

test('a used-up rate limit says so, when it resets, and that GITHUB_TOKEN raises it', async () => {
    const limited = (status: number, remaining: string) => {
        globalThis.fetch = (async () => new Response('{}', {
            status, headers: { 'x-ratelimit-remaining': remaining, 'x-ratelimit-reset': '1800000000' },
        })) as typeof fetch;
    };
    limited(403, '0');
    await assert.rejects((await load()).githubJson(CLI),
        /GitHub answered 403 for .*: its API's rate limit is used up until 2027-01-15T08:00:00\.000Z; set GITHUB_TOKEN/);
    limited(429, '0');
    process.env.GITHUB_TOKEN = 'secret';
    await assert.rejects((await load()).githubJson(CLI), (e: Error) => /rate limit is used up/.test(e.message) && !/GITHUB_TOKEN/.test(e.message));
    // A 403 that isn't the rate limit (a private repository, say) says only the status.
    limited(403, '17');
    await assert.rejects((await load()).githubJson(CLI), (e: Error) => e.message === `GitHub answered 403 for ${CLI}`);
});

test('each Linux system installs from the package repository first, and the file the download button saves just this once', async () => {
    github({
        'repos/liberation-data/fornax-studio': [200, { private: false }],
        'repos/liberation-data/fornax-studio/releases/latest': [200, { tag_name: '0.3.1', html_url: 'https://example.test/', assets: [asset('fornax-studio.deb'), asset('fornax-studio.rpm')] }],
    });
    const { studioInstalls, studioRelease } = await load();
    const installs = studioInstalls(await studioRelease());
    const by = Object.fromEntries(installs.map((it) => [it.kind, it]));
    assert.equal(by.rpm.repoCommand, 'sudo curl -fsSLo /etc/yum.repos.d/liberation-data.repo https://packages.liberation-data.com/liberation-data.repo && sudo dnf install fornax-studio');
    assert.equal(by.rpm.upgradeCommand, 'sudo dnf upgrade');
    assert.equal(by.rpm.fileCommand, 'sudo dnf install ./fornax-studio.rpm');
    assert.equal(by.deb.repoCommand, 'sudo apt update && sudo apt install -y curl'
        + ' && sudo curl -fsSLo /etc/apt/keyrings/liberation-data.asc https://packages.liberation-data.com/liberation-data.asc'
        + ' && sudo curl -fsSLo /etc/apt/sources.list.d/liberation-data.sources https://packages.liberation-data.com/liberation-data.sources'
        + ' && sudo apt update && sudo apt install fornax-studio');
    assert.equal(by.deb.upgradeCommand, 'sudo apt update && sudo apt upgrade');
    assert.equal(by.deb.fileCommand, 'sudo apt install ./fornax-studio.deb');
    assert.deepEqual(installs.map((it) => it.distro), ['Debian / Ubuntu', 'Fedora / RHEL']);
});

test('each Linux install keeps its release file, link and size for the once-only download, and no release offers none', async () => {
    const { studioInstalls } = await load();
    const rpm = 'https://github.com/liberation-data/fornax-studio/releases/download/v0.4.4/fornax-studio-linux-x86_64.rpm';
    const deb = 'https://github.com/liberation-data/fornax-studio/releases/download/v0.4.4/fornax-studio-linux-amd64.deb';
    const installs = studioInstalls({ version: '0.4.4', url: 'https://example.test/r', mac: {},
        linux: [{ label: 'Fedora / RHEL', url: rpm, size: '180 MB' }, { label: 'Debian / Ubuntu', url: deb, size: '232 MB' }] });
    assert.deepEqual(installs.map((it) => [it.kind, it.distro, it.file, it.url, it.size, it.fileCommand]), [
        ['rpm', 'Fedora / RHEL', 'fornax-studio-linux-x86_64.rpm', rpm, '180 MB', 'sudo dnf install ./fornax-studio-linux-x86_64.rpm'],
        ['deb', 'Debian / Ubuntu', 'fornax-studio-linux-amd64.deb', deb, '232 MB', 'sudo apt install ./fornax-studio-linux-amd64.deb'],
    ]);
    assert.deepEqual(studioInstalls(undefined), []);
});
