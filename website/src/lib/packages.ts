/**
 * Liberation Data's signed dnf and apt repository, packages.liberation-data.com, which carries Fornax4j Studio's Linux
 * packages: the lines that add it and install a package, so `dnf upgrade` or `apt update && apt upgrade` brings each new release. The apt line installs curl first: a fresh
 * Ubuntu Desktop has none. The
 * canonical lines, the key, older versions and how to remove the repository are in the packages README (README below);
 * these are its lines, kept here once for every page that shows them. Node's standard library only, so `npm test` covers it.
 */

/** The repository's own site. */
export const PACKAGES_SITE = 'https://packages.liberation-data.com';

/** The canonical install lines, the key, older versions, and how to remove the repository. The key's fingerprint is on PACKAGES_SITE. */
export const PACKAGES_README = 'https://github.com/liberation-data/packages#readme';

/** The repository's signing key's fingerprint, as dnf shows it when it imports the key (PACKAGES_SITE shows it in groups of four). */
export const PACKAGES_FINGERPRINT = 'F1B769C48B390A283C8C42F7110BB7F8963AB3E8';

/** Fornax4j Studio's package name in the repository (it also installs the `fornax` command). */
export const STUDIO_PACKAGE = 'fornax-studio';

/** The command that adds the repository and installs `pkg`, for an rpm (dnf) or a deb (apt) system. */
export const repoInstall = (kind: 'rpm' | 'deb', pkg: string): string => kind === 'rpm'
    ? `sudo curl -fsSLo /etc/yum.repos.d/liberation-data.repo ${PACKAGES_SITE}/liberation-data.repo && sudo dnf install ${pkg}`
    : 'sudo apt update && sudo apt install -y curl'
        + ` && sudo curl -fsSLo /etc/apt/keyrings/liberation-data.asc ${PACKAGES_SITE}/liberation-data.asc`
        + ` && sudo curl -fsSLo /etc/apt/sources.list.d/liberation-data.sources ${PACKAGES_SITE}/liberation-data.sources`
        + ` && sudo apt update && sudo apt install ${pkg}`;

/** The command that brings a newer version of what the repository installed. */
export const repoUpgrade = (kind: 'rpm' | 'deb'): string => kind === 'rpm' ? 'sudo dnf upgrade' : 'sudo apt update && sudo apt upgrade';
