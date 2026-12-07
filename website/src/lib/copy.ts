/**
 * The Models page's and the landing section's copy buttons. Each `[data-copy]` button is rendered `hidden`, after a
 * `[data-copy-fallback]` element showing the same command, since without script a button would be announced and do
 * nothing; this swaps them, and copies on a click, calling `say` with what was copied.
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
