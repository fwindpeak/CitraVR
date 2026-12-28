// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

#include <cstring>
#include <memory>
#include <string>
#include "common/alignment.h"
#include "common/logging/log.h"
#include "common/string_util.h"
#include "common/zstd_compression.h"
#include "core/core.h"
#include "core/file_sys/cia_container.h"
#include "core/hle/kernel/process.h"
#include "core/hle/service/am/am.h"
#include "core/loader/3dsx.h"
#include "core/loader/artic.h"
#include "core/loader/elf.h"
#include "core/loader/ncch.h"
#include "core/loader/smdh.h"

namespace Loader {

namespace {

bool IsValidCIAHeader(const FileSys::CIAHeader& header, u64 file_size, u64& out_content_offset) {
    constexpr u32 MAX_SECTION_SIZE = 16 * 1024 * 1024; // 16 MiB
    if (header.header_size != FileSys::CIA_HEADER_SIZE) {
        return false;
    }
    if (header.cert_size == 0 || header.cert_size > MAX_SECTION_SIZE || header.tik_size == 0 ||
        header.tik_size > MAX_SECTION_SIZE || header.tmd_size == 0 ||
        header.tmd_size > MAX_SECTION_SIZE) {
        return false;
    }

    const u64 cert_offset = Common::AlignUp(u64{header.header_size}, FileSys::CIA_SECTION_ALIGNMENT);
    const u64 tik_offset =
        Common::AlignUp(cert_offset + u64{header.cert_size}, FileSys::CIA_SECTION_ALIGNMENT);
    const u64 tmd_offset =
        Common::AlignUp(tik_offset + u64{header.tik_size}, FileSys::CIA_SECTION_ALIGNMENT);
    const u64 content_offset =
        Common::AlignUp(tmd_offset + u64{header.tmd_size}, FileSys::CIA_SECTION_ALIGNMENT);

    if (content_offset > file_size || header.content_size > file_size - content_offset) {
        return false;
    }

    out_content_offset = content_offset;
    return true;
}

bool IdentifyCIA(FileUtil::IOFile* file) {
    if (!file || !file->IsOpen()) {
        return false;
    }

    std::optional<u32> magic_zstd = FileUtil::Z3DSReadIOFile::GetUnderlyingFileMagic(file);
    if (magic_zstd.has_value()) {
        return *magic_zstd == MakeMagic('C', 'I', 'A', '\0');
    }

    const u64 file_size = file->GetSize();
    if (file_size < sizeof(FileSys::CIAHeader)) {
        return false;
    }

    FileSys::CIAHeader header{};
    if (!file->Seek(0, SEEK_SET) || file->ReadBytes(&header, sizeof(header)) != sizeof(header)) {
        return false;
    }

    u64 content_offset = 0;
    if (!IsValidCIAHeader(header, file_size, content_offset)) {
        return false;
    }

    u32 magic = 0;
    if (content_offset + 0x104 > file_size || !file->Seek(content_offset + 0x100, SEEK_SET) ||
        file->ReadBytes(&magic, sizeof(magic)) != sizeof(magic)) {
        return false;
    }

    return magic == MakeMagic('N', 'C', 'C', 'H');
}

bool ParseCIA(FileUtil::IOFile& raw_file, u64& out_ncch_offset,
              std::unique_ptr<SMDH>& out_meta_smdh) {
    if (!raw_file.IsOpen()) {
        return false;
    }

    std::unique_ptr<FileUtil::IOFile> owned_reader;
    FileUtil::IOFile* file = &raw_file;

    if (FileUtil::Z3DSReadIOFile::GetUnderlyingFileMagic(&raw_file).has_value()) {
        auto reopened = std::make_unique<FileUtil::IOFile>(raw_file.Filename(), "rb");
        if (!reopened->IsOpen()) {
            return false;
        }
        owned_reader = std::make_unique<FileUtil::Z3DSReadIOFile>(std::move(reopened));
        file = owned_reader.get();
    }

    const u64 file_size = file->GetSize();
    if (file_size < sizeof(FileSys::CIAHeader)) {
        return false;
    }

    FileSys::CIAHeader header{};
    if (!file->Seek(0, SEEK_SET) || file->ReadBytes(&header, sizeof(header)) != sizeof(header)) {
        return false;
    }

    u64 first_content_offset = 0;
    if (!IsValidCIAHeader(header, file_size, first_content_offset)) {
        return false;
    }

    FileSys::CIAContainer container;
    if (!file->Seek(0, SEEK_SET) || container.Load(file) != ResultStatus::Success) {
        return false;
    }

    const auto& tmd = container.GetTitleMetadata();
    const auto* cia_header = container.GetHeader();
    if (!cia_header || tmd.GetContentCount() == 0) {
        return false;
    }

    bool found_ncch = false;
    u64 running_offset = first_content_offset;
    for (std::size_t i = 0; i < tmd.GetContentCount(); ++i) {
        const u64 content_size = container.GetContentSize(i);
        if (cia_header->IsContentPresent(i) && running_offset + 0x200 <= file_size) {
            u32 magic = 0;
            if (file->Seek(running_offset + 0x100, SEEK_SET) &&
                file->ReadBytes(&magic, sizeof(magic)) == sizeof(magic) &&
                magic == MakeMagic('N', 'C', 'C', 'H')) {
                out_ncch_offset = running_offset;
                found_ncch = true;
                break;
            }
        }
        if (content_size > file_size - running_offset) {
            break;
        }
        running_offset += content_size;
    }

    if (!found_ncch) {
        return false;
    }

    if (container.GetSMDH()) {
        out_meta_smdh = std::make_unique<SMDH>();
        std::memcpy(out_meta_smdh.get(), container.GetSMDH().get(), sizeof(SMDH));
    }

    return true;
}

} // namespace

FileType IdentifyFile(FileUtil::IOFile& file) {
    FileType type;

#define CHECK_TYPE(loader)                                                                         \
    type = AppLoader_##loader::IdentifyType(&file);                                                \
    if (FileType::Error != type)                                                                   \
        return type;

    CHECK_TYPE(THREEDSX)
    CHECK_TYPE(ELF)
    CHECK_TYPE(NCCH)

#undef CHECK_TYPE

    if (IdentifyCIA(&file)) {
        return FileType::CIA;
    }

    return FileType::Unknown;
}

FileType IdentifyFile(const std::string& file_name) {
    FileUtil::IOFile file(file_name, "rb");
    if (!file.IsOpen()) {
        LOG_ERROR(Loader, "Failed to load file {}", file_name);
        return FileType::Unknown;
    }

    return IdentifyFile(file);
}

FileType GuessFromExtension(const std::string& extension_) {
    std::string extension = Common::ToLower(extension_);

    if (extension == ".elf" || extension == ".axf")
        return FileType::ELF;

    if (extension == ".cci" || extension == ".zcci" || extension == ".3ds")
        return FileType::CCI;

    if (extension == ".cxi" || extension == ".app" || extension == ".zcxi")
        return FileType::CXI;

    if (extension == ".3dsx" || extension == ".z3dsx")
        return FileType::THREEDSX;

    if (extension == ".cia" || extension == ".zcia")
        return FileType::CIA;

    return FileType::Unknown;
}

const char* GetFileTypeString(FileType type, bool is_compressed) {
    switch (type) {
    case FileType::CCI:
        return is_compressed ? "NCSD (Z)" : "NCSD";
    case FileType::CXI:
        return is_compressed ? "NCCH (Z)" : "NCCH";
    case FileType::CIA:
        return is_compressed ? "CIA (Z)" : "CIA";
    case FileType::ELF:
        return "ELF";
    case FileType::THREEDSX:
        return is_compressed ? "3DSX (Z)" : "3DSX";
    case FileType::ARTIC:
        return "ARTIC";
    case FileType::Error:
    case FileType::Unknown:
        break;
    }

    return "unknown";
}

/**
 * Get a loader for a file with a specific type
 * @param file The file to load
 * @param type The type of the file
 * @param filename the file name (without path)
 * @param filepath the file full path (with name)
 * @return std::unique_ptr<AppLoader> a pointer to a loader object;  nullptr for unsupported type
 */
static std::unique_ptr<AppLoader> GetFileLoader(Core::System& system, FileUtil::IOFile&& file,
                                                FileType type, const std::string& filename,
                                                const std::string& filepath) {
    switch (type) {

    // 3DSX file format.
    case FileType::THREEDSX:
        return std::make_unique<AppLoader_THREEDSX>(system, std::move(file), filename, filepath);

    // Standard ELF file format.
    case FileType::ELF:
        return std::make_unique<AppLoader_ELF>(system, std::move(file), filename);

    // NCCH/NCSD container formats.
    case FileType::CXI:
    case FileType::CCI:
        return std::make_unique<AppLoader_NCCH>(system, std::move(file), filepath);

    // CIA container format (supports .cia and Z3DS-compressed .zcia).
    case FileType::CIA: {
        u64 ncch_offset = 0;
        std::unique_ptr<SMDH> meta_smdh;
        if (!ParseCIA(file, ncch_offset, meta_smdh)) {
            LOG_ERROR(Loader, "Failed to parse CIA file {}", filepath);
            return nullptr;
        }
        return std::make_unique<AppLoader_NCCH>(system, std::move(file), filepath, ncch_offset,
                                                FileType::CIA, std::move(meta_smdh));
    }

    case FileType::ARTIC: {
        Apploader_Artic::ArticInitMode mode = Apploader_Artic::ArticInitMode::NONE;
        if (filename.starts_with("articinio://")) {
            mode = Apploader_Artic::ArticInitMode::O3DS;
        } else if (filename.starts_with("articinin://")) {
            mode = Apploader_Artic::ArticInitMode::N3DS;
        }
        auto strToUInt = [](const std::string& str) -> int {
            char* pEnd = NULL;
            unsigned long ul = ::strtoul(str.c_str(), &pEnd, 10);
            if (*pEnd)
                return -1;
            return static_cast<int>(ul);
        };

        u16 port = 5543;
        std::string server_addr = filename.substr(12);
        auto pos = server_addr.find(":");
        if (pos != server_addr.npos) {
            int newVal = strToUInt(server_addr.substr(pos + 1));
            if (newVal >= 0 && newVal <= 0xFFFF) {
                port = static_cast<u16>(newVal);
                server_addr = server_addr.substr(0, pos);
            }
        }
        return std::make_unique<Apploader_Artic>(system, server_addr, port, mode);
    }

    default:
        return nullptr;
    }
}

std::unique_ptr<AppLoader> GetLoader(const std::string& filename) {
    if (filename.starts_with("articbase://") || filename.starts_with("articinio://") ||
        filename.starts_with("articinin://")) {
        return GetFileLoader(Core::System::GetInstance(), FileUtil::IOFile(), FileType::ARTIC,
                             filename, "");
    }

    FileUtil::IOFile file(filename, "rb");
    if (!file.IsOpen()) {
        LOG_ERROR(Loader, "Failed to load file {}", filename);
        return nullptr;
    }

    std::string filename_filename, filename_extension;
    Common::SplitPath(filename, nullptr, &filename_filename, &filename_extension);

    FileType type = IdentifyFile(file);
    FileType filename_type = GuessFromExtension(filename_extension);

    if (type != filename_type) {
        // Do not show the error for CIA files, as their type cannot be determined.
        if (!(type == FileType::Unknown && filename_type == FileType::CIA)) {
            LOG_WARNING(Loader, "File {} has a different type than its extension.", filename);
        }

        if (FileType::Unknown == type)
            type = filename_type;
    }

    LOG_DEBUG(Loader, "Loading file {} as {}...", filename, GetFileTypeString(type));

    auto& system = Core::System::GetInstance();
    return GetFileLoader(system, std::move(file), type, filename_filename, filename);
}

std::optional<std::pair<Loader::AppLoader::CompressFileInfo, size_t>> GetCompressFileInfo(
    const std::string& filepath, bool compress) {
    Loader::AppLoader::CompressFileInfo compress_info{};
    compress_info.is_supported = false;
    size_t frame_size{};
    auto loader = Loader::GetLoader(filepath);
    if (loader && loader->GetFileType() != FileType::CIA) {
        compress_info = loader->GetCompressFileInfo();
        frame_size = FileUtil::Z3DSWriteIOFile::DEFAULT_FRAME_SIZE;
    } else {
        bool is_compressed = false;
        if (Service::AM::CheckCIAToInstall(filepath, is_compressed, compress ? true : false) ==
            Service::AM::InstallStatus::Success) {
            compress_info.is_supported = true;
            compress_info.is_compressed = is_compressed;
            compress_info.recommended_compressed_extension = "zcia";
            compress_info.recommended_uncompressed_extension = "cia";
            compress_info.underlying_magic = std::array<u8, 4>({'C', 'I', 'A', '\0'});
            frame_size = FileUtil::Z3DSWriteIOFile::DEFAULT_CIA_FRAME_SIZE;
            if (compress) {
                auto meta_info = Service::AM::GetCIAInfos(filepath);
                if (meta_info.Succeeded()) {
                    const auto& meta_info_val = meta_info.Unwrap();
                    std::vector<u8> value(sizeof(Service::AM::TitleInfo));
                    memcpy(value.data(), &meta_info_val.first, sizeof(Service::AM::TitleInfo));
                    compress_info.default_metadata.emplace("titleinfo", value);
                    if (meta_info_val.second) {
                        value.resize(sizeof(Loader::SMDH));
                        memcpy(value.data(), meta_info_val.second.get(), sizeof(Loader::SMDH));
                        compress_info.default_metadata.emplace("smdh", value);
                    }
                }
            }
        }
    }

    if (!compress_info.is_supported) {
        LOG_ERROR(Frontend,
                  "Error {} file {}, the selected file is not a compatible 3DS ROM format or is "
                  "encrypted.",
                  compress ? "compressing" : "decompressing", filepath);
        return {};
    }
    if (compress_info.is_compressed && compress) {
        LOG_ERROR(Frontend, "Error compressing file {}, the selected file is already compressed",
                  filepath);
        return {};
    }
    if (!compress_info.is_compressed && !compress) {
        LOG_ERROR(Frontend,
                  "Error decompressing file {}, the selected file is already decompressed",
                  filepath);
        return {};
    }

    return std::pair(compress_info, frame_size);
}

} // namespace Loader
