package org.liberationdata.fornax.api.plugin;

/** The server's API keys, as {@link PluginContext#auth} gives them: checked, never shown. */
public interface PluginAuth {

    /**
     * Whether {@code key} is one of the server's API keys: its {@code --api-key}, or one of its keys file's, as the file
     * is now (a key added or revoked is seen within a second, as the server's own routes see it). Hashed and compared
     * in constant time. False for null, for the empty string, for every key while the keys file can't be read, and
     * when the server has no keys ({@link #required}).
     */
    boolean accepts(String key);

    /**
     * Whether the server takes API keys at all ({@code --api-key} or {@code --keys}). Without, it lets in every caller
     * its other checks let in, and {@link #accepts} accepts nothing: a plugin then does as the server does.
     */
    boolean required();
}
