#pragma once

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>

/**
 * Drag-to-place editor for the client's own on-screen widgets.
 *
 * The engine ships an adjustable-HUD class for the GTA touch buttons, but it is a hook stub with
 * every body commented out, and the SA-MP widgets drawn by this client (chat box, button panel,
 * voice button) never had a position key that anything applied. This editor covers those: it
 * drags them where the player wants and writes `[hud]` keys that are read at every start.
 *
 * It is drawn with the same ImGui layer the widgets use, so no new coordinates are invented and
 * the rectangle on screen is the rectangle the widget occupies.
 *
 * A stored position is a fraction of the display, `0.1234,0.5678`, not a pixel count. The editor
 * multiplies it by `DisplaySize` when it loads and divides by it when it saves, so a layout made
 * on a 2340x1080 phone lands in the same relative spot on a 1280x720 screen or after a rotation.
 * A line whose component is above 1.0 is a pixel position written by an older build; it is read
 * as pixels once and comes back as a fraction on the next save.
 */
class HudEditor {
public:
    /** One stored `[hud]` value resolved for the display it will be drawn on. */
    struct StoredPos {
        float x = 0.0f;        ///< display pixels
        float y = 0.0f;        ///< display pixels
        bool legacy = false;   ///< the line held pixels, not a fraction
        bool clamped = false;  ///< an out-of-range value was pulled back onto the display
    };

    /** Applies `[hud]` from settings.ini to the widgets, falling back to their built-in spots. */
    static void Load();

    /** Called every frame; does nothing unless the editor is open. */
    static void Draw();

    static void Toggle();
    static bool Visible();
    static void Close();

    /** Writes the current positions back to settings.ini. */
    static bool Save();

    /** Puts every widget back to the position the code initializes it with. */
    static void Reset();

    /** Path of the file the editor writes, kept in one place for the tests and docs. */
    static const char* SettingsPath();

    /** Parses one `x,y` pair; exposed so the reader and the writer agree on the format. */
    static bool ParsePair(const std::string& text, float* x, float* y);

    /** Formats a fraction pair. Values outside 0..1 are clamped, so a saved line is always valid. */
    static std::string FormatPair(float x, float y);

    /**
     * Resolves one stored pair for a display of `displayW` x `displayH`.
     *
     * The pair is a fraction of the display; a pair with a component above 1.0 is a legacy pixel
     * position and is returned as pixels. The result is clamped onto the display. Returns false
     * for an unparsable line, NaN/inf, or a fraction when the display size is not known yet.
     */
    static bool DecodePair(const std::string& text, float displayW, float displayH, StoredPos* out);

    /** Converts a pixel position into the fraction pair `FormatPair` writes. */
    static std::string EncodePair(float x, float y, float displayW, float displayH);
};

// Kept inline in the header so `bin/hud-check.py` can compile these four functions on their own and
// check the format with real inputs instead of a text match.
namespace hud_editor_detail {

inline float clamp01(float value)
{
    // NaN fails both comparisons; a corrupt line must not be written back as "nan".
    if (!(value > 0.0f)) return 0.0f;
    if (value > 1.0f) return 1.0f;
    return value;
}

} // namespace hud_editor_detail

inline bool HudEditor::ParsePair(const std::string& text, float* x, float* y)
{
    if (!x || !y) return false;
    const size_t comma = text.find(',');
    if (comma == std::string::npos) return false;
    try {
        const float parsedX = std::stof(text.substr(0, comma));
        const float parsedY = std::stof(text.substr(comma + 1));
        // NaN and inf never come from a real layout; asking for position 0 instead of refusing
        // would park a widget in the corner and hide the corruption.
        if (!std::isfinite(parsedX) || !std::isfinite(parsedY)) return false;
        *x = parsedX;
        *y = parsedY;
        return true;
    } catch (...) {
        return false;
    }
}

inline std::string HudEditor::FormatPair(float x, float y)
{
    char buffer[64];
    std::snprintf(buffer, sizeof(buffer), "%.4f,%.4f", hud_editor_detail::clamp01(x),
                  hud_editor_detail::clamp01(y));
    return std::string(buffer);
}

inline bool HudEditor::DecodePair(const std::string& text, float displayW, float displayH,
                                  StoredPos* out)
{
    if (!out) return false;
    float rawX = 0.0f;
    float rawY = 0.0f;
    if (!ParsePair(text, &rawX, &rawY)) return false;

    StoredPos result;
    if (rawX > 1.0f || rawY > 1.0f) {
        // Pixels from a build that predates fractions. The display is not needed to honour them.
        result.legacy = true;
        result.x = rawX;
        result.y = rawY;
    } else {
        // No display size means no safe way to turn a fraction into a position; leave the widget
        // on its built-in spot rather than dropping it at 0,0.
        if (!(displayW > 0.0f) || !(displayH > 0.0f)) return false;
        result.x = rawX * displayW;
        result.y = rawY * displayH;
    }

    if (displayW > 0.0f && displayH > 0.0f) {
        if (result.x < 0.0f) {
            result.x = 0.0f;
            result.clamped = true;
        }
        if (result.y < 0.0f) {
            result.y = 0.0f;
            result.clamped = true;
        }
        if (result.x > displayW) {
            result.x = displayW;
            result.clamped = true;
        }
        if (result.y > displayH) {
            result.y = displayH;
            result.clamped = true;
        }
    }

    *out = result;
    return true;
}

inline std::string HudEditor::EncodePair(float x, float y, float displayW, float displayH)
{
    if (!(displayW > 0.0f) || !(displayH > 0.0f)) return FormatPair(0.0f, 0.0f);
    return FormatPair(x / displayW, y / displayH);
}
