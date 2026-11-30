#include "main.h"
#include "imguiwrapper.h"
#include "uisettings.h"

#include "game/game.h"
#include "net/netgame.h"

#include <dirent.h>
#include <unistd.h>
#include <cctype>

// voice
#include "voice/MicroIcon.h"
#include "voice/SpeakerList.h"
#include "voice/include/util/Render.h"


extern UI* pUI;
extern CNetGame* pNetGame;

// Returns a path ImGui can actually open, or nullptr when nothing usable is on disk.
// ImGui asserts on an unreadable font file, so the caller must never pass it one.
// Order: the exact path, then a case-insensitive match in the same directory (the
// shipped tree has "Arial.ttf" while the client asks for "arial_bold.ttf"), then the
// same file name under <storage>fonts/ which is where the portable packs keep fonts.
static std::string s_resolvedFont;

const char* ResolveFontPath(const std::string& requested)
{
	if (requested.empty())
		return nullptr;

	if (access(requested.c_str(), F_OK) == 0)
		return requested.c_str();

	const size_t slash = requested.find_last_of('/');
	const std::string directory = (slash == std::string::npos) ? std::string(".") : requested.substr(0, slash);
	const std::string wanted = (slash == std::string::npos) ? requested : requested.substr(slash + 1);
	const std::string lowerWanted = [&] {
		std::string s = wanted;
		for (char& c : s) c = (char)tolower((unsigned char)c);
		return s;
	}();

	const auto matches = [&](const std::string& candidate) {
		if (candidate.size() < 4)
			return false;
		std::string lower = candidate;
		for (char& c : lower) c = (char)tolower((unsigned char)c);
		return lower == lowerWanted;
	};

	DIR* dir = opendir(directory.c_str());
	if (dir != nullptr)
	{
		struct dirent* entry;
		while ((entry = readdir(dir)) != nullptr)
		{
			if (!matches(entry->d_name))
				continue;
			s_resolvedFont = directory + "/" + entry->d_name;
			closedir(dir);
			Log("Font: requested %s, using %s", wanted.c_str(), s_resolvedFont.c_str());
			return s_resolvedFont.c_str();
		}
		closedir(dir);
	}

	// Portable packs keep the ttf set at <storage>fonts/ even when SAMP/fonts is thin.
	const std::string storage = (g_pszStorage && g_pszStorage[0]) ? g_pszStorage : "/storage/emulated/0/GTA/";
	const std::string alternate = storage + "fonts/" + wanted;
	if (access(alternate.c_str(), F_OK) == 0)
	{
		s_resolvedFont = alternate;
		Log("Font: requested %s, using %s", wanted.c_str(), s_resolvedFont.c_str());
		return s_resolvedFont.c_str();
	}

	return nullptr;
}


ImGuiWrapper::ImGuiWrapper(const ImVec2& display_size, const std::string& font_path)
{
	m_displaySize = display_size;
	m_renderer = 0;
	m_fontRaster = nullptr;
	m_fontPath = font_path;

	m_vertexBuffer = nullptr;
	m_vertexBufferSize = 10000;
}

ImGuiWrapper::~ImGuiWrapper()
{
	shutdown();
}

bool ImGuiWrapper::initialize()
{
    Log::traceLastFunc("ImGuiWrapper::initialize");

    IMGUI_CHECKVERSION();
    ImGui::CreateContext();

    ImGuiIO& io = ImGui::GetIO();
    io.DisplaySize = m_displaySize;
    io.DisplayFramebufferScale = ImVec2(1.0f, 1.0f);

    Log::addParameter("Loading font: %s", m_fontPath.c_str());
    ImFontConfig fontCfg;
    fontCfg.GlyphExtraSpacing.x = UISettings::outlineSize();

    static const ImWchar ranges[] =
            {
                    0x0020, 0x00FF, // Basic Latin + Latin Supplement
                    0x0400, 0x04FF, // Cyrillic + Cyrillic Supplement
                    0x0E00, 0x0E7F, // Thai
                    0x2DE0, 0x2DFF, // Cyrillic Extended-A
                    0xA640, 0xA69F, // Cyrillic Extended-B
                    0xF020, 0xF0FF,
                    0
            };

    // AddFontFromFileTTF() asserts when the file cannot be read, and an assert here is
    // SIGABRT before the first frame: a data tree without SAMP/fonts/arial_bold.ttf took
    // the client down inside InitGui after the texture databases had already loaded.
    // Never hand ImGui a path that does not exist: resolve the name, then fall back to
    // the embedded font, which always renders.
    const char* fontPath = ResolveFontPath(m_fontPath);
    ImFont* font = nullptr;
    if (fontPath != nullptr)
    {
        font = io.Fonts->AddFontFromFileTTF(fontPath, UISettings::fontSize(), &fontCfg, ranges);
    }
    if (font == nullptr)
    {
        Log("Font %s missing, using the embedded ImGui font", m_fontPath.c_str());
        font = io.Fonts->AddFontDefault();
    }

    if (font == nullptr)
    {
        Log::addParameter("font", font);
        return false;
    }

    createFontTexture();

    m_renderer = new ImGuiRenderer(ImGui::GetBackgroundDrawList(), font);

    // voice: SpeakerList/MicroIcon textures are only loaded by these callbacks,
    // and CVoiceRender::Init() registers them but never fires them itself.
    for (const auto& deviceInitCallback : CVoiceRender::deviceInitCallbacks) {
        if (deviceInitCallback != nullptr) {
            deviceInitCallback();
        }
    }

    return true;
}


void ImGuiWrapper::render()
{
	ImGui::NewFrame();


	// voice: this pump is the only driver of Plugin::MainLoop (voice capture,
	// playback and push-to-talk). Without it no voice channel is ever created.
	if (pUI != nullptr && pNetGame != nullptr) {

		CTextDrawPool* textDrawPool = pNetGame->GetTextDrawPool();

		if (pUI->dialog()->visible() || pUI->playertablist()->visible() ||
			(textDrawPool != nullptr && textDrawPool->GetState())) {
			SpeakerList::Hide();
			MicroIcon::Hide();
		}
		else if (MicroIcon::hasShowed) {
			SpeakerList::Show();
			MicroIcon::Show();
		}

		for (const auto& renderCallback : CVoiceRender::renderCallbacks) {
			if (renderCallback != nullptr) {
				renderCallback();
			}
		}
	}

	drawList();
	ImGui::EndFrame();
	ImGui::Render();
	renderDrawData(ImGui::GetDrawData());
}

void ImGuiWrapper::shutdown()
{
	Log::traceLastFunc("ImGuiWrapper::shutdown");

	// voice
	for (const auto& deviceFreeCallback : CVoiceRender::deviceFreeCallbacks) {
		if (deviceFreeCallback != nullptr) {
			deviceFreeCallback();
		}
	}

	destroyFontTexture();
}

void ImGuiWrapper::setupRenderState(ImDrawData* draw_data)
{
	RwRenderStateSet(rwRENDERSTATEZTESTENABLE, (void*)0);
	RwRenderStateSet(rwRENDERSTATEZWRITEENABLE, (void*)0);
	RwRenderStateSet(rwRENDERSTATEVERTEXALPHAENABLE, (void*)1);
	RwRenderStateSet(rwRENDERSTATESRCBLEND, (void*)rwBLENDSRCALPHA);
	RwRenderStateSet(rwRENDERSTATEDESTBLEND, (void*)rwBLENDINVSRCALPHA);
	RwRenderStateSet(rwRENDERSTATEFOGENABLE, (void*)0);
	RwRenderStateSet(rwRENDERSTATECULLMODE, (void*)rwCULLMODECULLNONE);
	RwRenderStateSet(rwRENDERSTATEBORDERCOLOR, (void*)0);
	RwRenderStateSet(rwRENDERSTATEALPHATESTFUNCTION, (void*)rwALPHATESTFUNCTIONGREATER);
	RwRenderStateSet(rwRENDERSTATEALPHATESTFUNCTIONREF, (void*)2);
	RwRenderStateSet(rwRENDERSTATETEXTUREFILTER, (void*)rwFILTERLINEAR);
	RwRenderStateSet(rwRENDERSTATETEXTUREADDRESS, (void*)rwTEXTUREADDRESSCLAMP);

}

void ImGuiWrapper::checkVertexBuffer(ImDrawData* draw_data)
{
	if (m_vertexBuffer == nullptr || m_vertexBufferSize < draw_data->TotalVtxCount)
	{
		Log::traceLastFunc("ImGuiWrapper::checkVertexBuffer");

		if (m_vertexBuffer)
		{
			delete m_vertexBuffer;
			m_vertexBuffer = nullptr;
		}

		m_vertexBufferSize = draw_data->TotalVtxCount + 10000;
		m_vertexBuffer = new RwIm2DVertex[m_vertexBufferSize];
		if (!m_vertexBuffer)
		{
			Log::addParameter("Buffer allocation error. Size", m_vertexBufferSize);
			return;
		}

		Log::addParameter("Vertex buffer reallocated. Size", m_vertexBufferSize);
	}

}

#include "game/sprite2d.h"
void ImGuiWrapper::renderDrawData(ImDrawData* draw_data)
{
	const RwReal nearScreenZ = CSprite2d::NearScreenZ;
	const RwReal recipNearClip = CSprite2d::RecipNearClip;

	checkVertexBuffer(draw_data);
	setupRenderState(draw_data);

	RwIm2DVertex* vtx_dst = m_vertexBuffer;
	int vtx_offset = 0;

	for (int n = 0; n < draw_data->CmdListsCount; n++)
	{
		const ImDrawList* cmd_list = draw_data->CmdLists[n];
		const ImDrawVert* vtx_src = cmd_list->VtxBuffer.Data;
		const ImDrawIdx* idx_src = cmd_list->IdxBuffer.Data;

		for (int i = 0; i < cmd_list->VtxBuffer.Size; i++)
		{
			RwIm2DVertexSetScreenX(vtx_dst, vtx_src->pos.x);
			RwIm2DVertexSetScreenY(vtx_dst, vtx_src->pos.y);
			RwIm2DVertexSetScreenZ(vtx_dst, nearScreenZ);
			RwIm2DVertexSetRecipCameraZ(vtx_dst, recipNearClip);
			vtx_dst->emissiveColor = vtx_src->col;
			RwIm2DVertexSetU(vtx_dst, vtx_src->uv.x, recipCameraZ);
			RwIm2DVertexSetV(vtx_dst, vtx_src->uv.y, recipCameraZ);

			vtx_dst++;
			vtx_src++;
		}

		const ImDrawIdx* idx_buffer = cmd_list->IdxBuffer.Data;
		for (int cmd_i = 0; cmd_i < cmd_list->CmdBuffer.Size; cmd_i++)
		{
			const ImDrawCmd* pcmd = &cmd_list->CmdBuffer[cmd_i];
			if (pcmd->UserCallback)
			{
				pcmd->UserCallback(cmd_list, pcmd);
			}
			else
			{
				ImVec4 clip_rect;
				clip_rect.x = pcmd->ClipRect.x;
				clip_rect.y = pcmd->ClipRect.w;
				clip_rect.z = pcmd->ClipRect.z;
				clip_rect.w = pcmd->ClipRect.y;
				SetScissorRect((void*)&clip_rect);

				RwRenderStateSet(rwRENDERSTATETEXTURERASTER, (void*)pcmd->TextureId);
				RwIm2DRenderIndexedPrimitive(rwPRIMTYPETRILIST,
					&m_vertexBuffer[vtx_offset], (RwInt32)cmd_list->VtxBuffer.Size,
					(RwImVertexIndex*)idx_buffer, pcmd->ElemCount);
				RwRenderStateSet(rwRENDERSTATETEXTURERASTER, (void*)0);

				clip_rect = { 0.0f, 0.0f, 0.0f, 0.0f };
				SetScissorRect((void*)&clip_rect);
			}

			idx_buffer += pcmd->ElemCount;
		}
		vtx_offset += cmd_list->VtxBuffer.Size;
	}

}

bool ImGuiWrapper::createFontTexture()
{
	Log::traceLastFunc("ImGuiWrapper::createFontTexture");

	ImGuiIO& io = ImGui::GetIO();
	unsigned char* pxs;
	int width, height, bytes_per_pixel;
	io.Fonts->GetTexDataAsRGBA32(&pxs, &width, &height, &bytes_per_pixel);

	RwImage* font_img = RwImageCreate(width, height, bytes_per_pixel * 8);
	RwImageAllocatePixels(font_img);

	if (font_img == nullptr)
	{
		Log::addParameter("Font image pointer", font_img);
		return false;
	}

	RwUInt8* pixels = font_img->cpPixels;
	for (int y = 0; y < font_img->height; y++)
	{
		memcpy((void*)pixels, pxs + font_img->stride * y, font_img->stride);
		pixels += font_img->stride;
	}

	RwInt32 w, h, d, flags;
	RwImageFindRasterFormat(font_img, rwRASTERTYPETEXTURE, &w, &h, &d, &flags);
	m_fontRaster = RwRasterCreate(w, h, d, flags);
	if (m_fontRaster == nullptr)
	{
		Log::addParameter("font raster pointer", m_fontRaster);
		return false;
	}

	m_fontRaster = RwRasterSetFromImage(m_fontRaster, font_img);
	io.Fonts->TexID = (ImTextureID*)m_fontRaster;

	RwImageDestroy(font_img);

	Log::addParameter("Atlas width", width);
	Log::addParameter("Atlas height", height);
	return true;

}

void ImGuiWrapper::destroyFontTexture()
{
	if (m_fontRaster)
	{
		ImGuiIO& io = ImGui::GetIO();
		RwRasterDestroy(m_fontRaster);
		m_fontRaster = nullptr;
		io.Fonts->TexID = (ImTextureID)0;
	}

}