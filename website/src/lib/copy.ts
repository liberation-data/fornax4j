/**
 * The site's copy buttons: the Models page's, and the landing page's (hero, command line, model cards, Studio
 * downloads). Copies a `[data-copy]` button's command on a click, calling `say` with what was copied. A button rendered
 * `hidden` after a `[data-copy-fallback]` element showing the same command (as without script it would be announced
 * and do nothing) is swapped in for it.
 */
export const enableCopy = (root: ParentNode, say: (copied: string) => void): void => {
    for (const button of root.querySelectorAll<HTMLButtonElement>('button[data-copy]')) {
        const fallback = button.previousElementSibling;
        if (fallback instanceof HTMLElement && fallback.matches('[data-copy-fallback]')) fallback.hidden = true;
        button.hidden = false;
        button.addEventListener('click', async () => {
            try {
                await navigator.clipboard.writeText(button.dataset.copy ?? '');
                button.classList.add('done');
                say(button.dataset.copy ?? '');
                setTimeout(() => button.classList.remove('done'), 1200);
            } catch {
                /* No clipboard (an insecure context): the command is on screen to select. */
            }
        });
    }
};
