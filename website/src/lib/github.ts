/**
 * Fornax4j Studio's latest release on GitHub, fetched when the site is built, as drivine.org does for Drivine Studio: a
 * visitor's browser never calls GitHub, and the scheduled build keeps it fresh. What can't be fetched is left out, and
 * the page says the downloads are on their way instead.
 */
export const STUDIO = { name: 'Fornax4j Studio', repo: 'liberation-data/fornax-studio' } as const;
export const studioUrl = `https://github.com/${STUDIO.repo}`;

/** A GET of GitHub's API, with GITHUB_TOKEN if it's set, given up after 10 s. */
const github = (path: string): Promise<Response> => {
    const headers: Record<string, string> = { Accept: 'application/vnd.github+json' };
    if (process.env.GITHUB_TOKEN) {
        headers.Authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
    }
    return fetch(`https://api.github.com/${path}`, { headers, signal: AbortSignal.timeout(10_000) });
};

/**
 * GitHub's API's JSON answer for `path`; an error unless it answers 2xx, which says so when it is the rate limit (60
 * requests an hour without GITHUB_TOKEN) and when it resets.
 */
export const githubJson = async (path: string): Promise<any> => {
    const response = await github(path);
    if (!response.ok) {
        const reset = Number(response.headers.get('x-ratelimit-reset'));
        const limited = (response.status === 403 || response.status === 429)
            && response.headers.get('x-ratelimit-remaining') === '0';
        throw new Error(`GitHub answered ${response.status} for ${path}${limited
            ? `: its API's rate limit is used up${reset > 0 ? ` until ${new Date(reset * 1000).toISOString()}` : ''}`
                + `${process.env.GITHUB_TOKEN ? '' : '; set GITHUB_TOKEN (any GitHub token) for a higher limit'}`
            : ''}`);
    }
    return response.json();
};

/** One downloadable build of Fornax4j Studio: a short label for its button, where GitHub serves the file, and its size. */
export interface Download {
    label: string;
    url: string;
    size: string;
}

/** Fornax4j Studio's latest release: its version, its release page, and the per-platform installers attached to it. */
export interface StudioRelease {
    version: string;
    url: string;
    mac: { appleSilicon?: Download };
    linux: Download[];
}

/** A release's attached file, as GitHub's API lists it. */
export interface Asset {
    name: string;
    size: number;
    browser_download_url: string;
}

/** A GitHub asset's size the way a download link shows it: whole megabytes. */
const megabytes = (bytes: number): string => `${Math.round(bytes / 1_000_000)} MB`;

async function fetchStudioRelease(): Promise<StudioRelease | undefined> {
    // A private repository's assets are no download for a visitor, even if this build's token can see them.
    if (!(await studioRepoPublic())) {
        return undefined;
    }
    // `releases/latest` is GitHub's newest published, non-prerelease, non-draft release, so a draft or a pre-release
    // build is never offered here.
    const release = await githubJson(`repos/${STUDIO.repo}/releases/latest`);
    const version = typeof release?.tag_name === 'string' ? release.tag_name.replace(/^v/, '') : undefined;
    if (!version || typeof release.html_url !== 'string') {
        return undefined;
    }
    const assets: Asset[] = Array.isArray(release.assets) ? release.assets : [];
    const download = (match: (name: string) => boolean, label: string): Download | undefined => {
        const asset = assets.find((a) => match(a.name));
        return asset ? { label, url: asset.browser_download_url, size: megabytes(asset.size) } : undefined;
    };
    // fornax-studio-mac-arm64.dmg: package.json's mac.artifactName. Older releases' x64 dmg isn't offered: Intel Macs
    // aren't supported (#123).
    const mac = {
        appleSilicon: download((name) => name.endsWith('.dmg') && name.includes('arm64'), 'Apple Silicon'),
    };
    // The two native installers, labelled by the distros that use them. A software-centre can't open a local package on
    // current Fedora/GNOME, so the page's install hint gives the terminal command for each.
    const linux = [
        download((name) => name.endsWith('.deb'), 'Debian / Ubuntu'),
        download((name) => name.endsWith('.rpm'), 'Fedora / RHEL'),
    ].filter((d): d is Download => d !== undefined);
    // A release with no installer for any platform is no download.
    if (!mac.appleSilicon && linux.length === 0) {
        return undefined;
    }
    return { version, url: release.html_url, mac, linux };
}

let studio: Promise<StudioRelease | undefined> | undefined;

/**
 * Fornax4j Studio's latest release and the installers it attached, fetched once per build. If the fetch fails (the
 * repository is still private, or GitHub can't be reached), or the release has no installers, there is none, and the
 * page says the downloads are coming.
 */
export function studioRelease(): Promise<StudioRelease | undefined> {
    studio ??= fetchStudioRelease().catch(() => undefined);
    return studio;
}

export const FORNAX_REPO = 'liberation-data/fornax4j';

/** The fornax command's latest release: its version and its release page. */
export interface CliRelease {
    version: string;
    url: string;
}

async function fetchCliRelease(): Promise<CliRelease | undefined> {
    const release = await githubJson(`repos/${FORNAX_REPO}/releases/latest`);
    // A release whose zips aren't attached yet isn't one install.sh can install.
    const zips = Array.isArray(release?.assets) && release.assets.some((a: Asset) => /^fornax-cli-.*\.zip$/.test(a.name));
    return zips && /^v?\d/.test(release.tag_name) && typeof release.html_url === 'string'
        ? { version: release.tag_name.replace(/^v/, ''), url: release.html_url }
        : undefined;
}

let cli: Promise<CliRelease | undefined> | undefined;

/** The release install.sh installs, fetched once per build; undefined if GitHub can't say, and the page shows no version. */
export function cliRelease(): Promise<CliRelease | undefined> {
    cli ??= fetchCliRelease().catch(() => undefined);
    return cli;
}

/** Liberation Data's package repository: signed dnf and apt repositories that carry Fornax4j Studio's releases. */
export const PACKAGES = 'https://packages.liberation-data.com';

/** An installer for Linux and the terminal command that installs it. */
export interface LinuxInstall {
    kind: 'rpm' | 'deb';
    distro: string;
    /** Adds the package repository and installs from it, so `dnf upgrade` / `apt upgrade` bring later releases. */
    command: string;
    /** The single file, for a machine that shouldn't add the repository. */
    url: string;
    file: string;
    size: string;
}

/**
 * Copy-and-paste installs for Linux, one line each: add the package repository (its .repo file for dnf; the key in
 * /etc/apt/keyrings and a deb822 .sources file for apt), then install. A release's own .rpm / .deb stays the download
 * alternative.
 */
export function studioInstalls(release: StudioRelease | undefined): LinuxInstall[] {
    return (release?.linux ?? []).flatMap((d): LinuxInstall[] => {
        const file = d.url.split('/').pop() ?? '';
        const it = { url: d.url, file, size: d.size };
        if (file.endsWith('.rpm')) {
            const command = `sudo curl -fsSLo /etc/yum.repos.d/liberation-data.repo ${PACKAGES}/liberation-data.repo && sudo dnf install fornax-studio`;
            return [{ ...it, kind: 'rpm', distro: 'Fedora / RHEL', command }];
        }
        if (file.endsWith('.deb')) {
            const command = `sudo curl -fsSLo /etc/apt/keyrings/liberation-data.asc ${PACKAGES}/liberation-data.asc`
                + ` && sudo curl -fsSLo /etc/apt/sources.list.d/liberation-data.sources ${PACKAGES}/liberation-data.sources`
                + ' && sudo apt update && sudo apt install fornax-studio';
            return [{ ...it, kind: 'deb', distro: 'Debian / Ubuntu', command }];
        }
        return [];
    });
}

let open: Promise<boolean> | undefined;

/** Whether anyone can see Fornax4j Studio's repository, so the page links to it only once it is public. Asked once per build. */
export function studioRepoPublic(): Promise<boolean> {
    open ??= github(`repos/${STUDIO.repo}`)
        .then(async (response) => response.ok && (await response.json()).private === false)
        .catch(() => false);
    return open;
}

/** A public repo's star count for the nav's GitHub menu, fetched at build time; undefined if GitHub can't say. */
export async function repoStars(repo: string): Promise<number | undefined> {
    try {
        const it = await githubJson(`repos/${repo}`);
        return typeof it?.stargazers_count === 'number' ? it.stargazers_count : undefined;
    } catch {
        return undefined;
    }
}
