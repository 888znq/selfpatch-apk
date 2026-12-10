import { trainSemanticPhrase, hasSemanticPhrase } from "./intent-embed.js";

export const NAV_SEED_PHRASES = [
    { text: "close this pane", intent: "close_pane" },
    { text: "close this window", intent: "close_pane" },
    { text: "go full screen", intent: "toggle_fullscreen" },
    { text: "maximize this window", intent: "toggle_fullscreen" },
    { text: "zoom in on this page", intent: "zoom_in" },
    { text: "make the text bigger", intent: "zoom_in" },
    { text: "zoom out a bit", intent: "zoom_out" },
    { text: "make everything smaller", intent: "zoom_out" },
    { text: "reset the zoom level", intent: "zoom_reset" },
    { text: "equalize split panes", intent: "equalize_panes" },
    { text: "go back", intent: "go_back" },
    { text: "previous page", intent: "go_back" },
    { text: "go forward", intent: "go_forward" },
    { text: "next page", intent: "go_forward" },
    { text: "reload this page", intent: "reload_pane" },
    { text: "refresh page", intent: "reload_pane" },
    { text: "scroll down", intent: "scroll_down" },
    { text: "scroll up", intent: "scroll_up" },
    { text: "open my apps", intent: "open_apps" },
    { text: "show me the apps list", intent: "open_apps" },
    { text: "pull in my github pages apps", intent: "import_github" },
    { text: "scan my github for apps", intent: "import_github" },
    { text: "show smart sites", intent: "open_smart_sites" },
    { text: "open downloads", intent: "open_downloads" },
    { text: "open the developer tools bar", intent: "toggle_dev" },
    { text: "reload the whole system", intent: "reload_app" },
    { text: "restart everything", intent: "reload_app" }
];

export async function seedSemanticNavigation() {
    let added = 0;
    for (const { text, intent } of NAV_SEED_PHRASES) {
        if (!hasSemanticPhrase(text)) {
            await trainSemanticPhrase(text, intent);
            added++;
        }
    }
    return added;
}