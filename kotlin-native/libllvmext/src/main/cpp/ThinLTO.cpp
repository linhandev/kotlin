#include "CAPIExtensions.h"
#include "llvm/ADT/SmallString.h"
#include "llvm/ADT/StringSet.h"
#include "llvm/BinaryFormat/Magic.h"
#include "llvm/IR/DiagnosticInfo.h"
#include "llvm/IR/DiagnosticPrinter.h"
#include "llvm/LTO/LTO.h"
#include "llvm/Object/Archive.h"
#include "llvm/Object/ObjectFile.h"
#include "llvm/Support/CachePruning.h"
#include "llvm/Support/Caching.h"
#include "llvm/Support/Path.h"
#include "llvm/Support/Threading.h"

#include <mutex>
#include <vector>

using namespace llvm;

namespace {
class ThinLink {
  StringRef OutputDir;
  std::vector<std::unique_ptr<MemoryBuffer>> Buffers;
  std::vector<std::unique_ptr<lto::InputFile>> Modules;
  StringSet<> NativeReferences;
  unsigned NativeCount = 0;

  using Symbol = lto::InputFile::Symbol;

  static bool prefer(const Symbol &Candidate, const Symbol &Current) {
    if (Candidate.isWeak() != Current.isWeak())
      return !Candidate.isWeak();
    if (Candidate.isCommon() != Current.isCommon())
      return !Candidate.isCommon();
    return Candidate.isCommon() && Candidate.getCommonSize() > Current.getCommonSize();
  }

  Error writeObject(const Twine &Name, StringRef Bytes) {
    SmallString<256> Path(OutputDir);
    sys::path::append(Path, Name);
    return writeToOutput(Path, [&](raw_ostream &OS) {
      OS << Bytes;
      return Error::success();
    });
  }

  Error addMember(MemoryBufferRef Buffer) {
    if (identify_magic(Buffer.getBuffer()) == file_magic::bitcode) {
      auto ID = ("module-" + Twine(Modules.size()) + ".bc").str();
      Buffers.push_back(MemoryBuffer::getMemBufferCopy(Buffer.getBuffer(), ID));
      auto Input = lto::InputFile::create(Buffers.back()->getMemBufferRef());
      if (!Input)
        return Input.takeError();
      Modules.push_back(std::move(*Input));
      return Error::success();
    }

    auto Obj = object::ObjectFile::createObjectFile(Buffer);
    if (!Obj)
      return Obj.takeError();
    for (const auto &Symbol : (*Obj)->symbols()) {
      auto Flags = Symbol.getFlags();
      if (!Flags)
        return Flags.takeError();
      if (*Flags & object::SymbolRef::SF_Undefined) {
        auto Name = Symbol.getName();
        if (!Name)
          return Name.takeError();
        NativeReferences.insert(*Name);
      }
    }
    return writeObject("native-" + Twine(NativeCount++) + ".o", Buffer.getBuffer());
  }

public:
  explicit ThinLink(StringRef OutputDir) : OutputDir(OutputDir) {}

  Error addFile(StringRef Path) {
    auto File = MemoryBuffer::getFile(Path, false, false);
    if (!File)
      return createFileError(Path, File.getError());
    auto Buffer = (*File)->getMemBufferRef();
    if (identify_magic(Buffer.getBuffer()) != file_magic::archive)
      return addMember(Buffer);
    auto Archive = object::Archive::create(Buffer);
    if (!Archive)
      return Archive.takeError();
    Error Err = Error::success();
    for (auto &Child : (*Archive)->children(Err)) {
      auto Member = Child.getMemoryBufferRef();
      if (!Member)
        return Member.takeError();
      if (auto E = addMember(*Member))
        return E;
    }
    return Err;
  }

  Error run(StringRef CacheDir, unsigned Threads) {
    std::mutex Lock;
    std::string Errors;
    lto::Config Config;
    Config.OptLevel = 3;
    Config.CGOptLevel = CodeGenOptLevel::Aggressive;
    Config.DiagHandler = [&](const DiagnosticInfo &Info) {
      if (Info.getSeverity() != DS_Error)
        return;
      std::lock_guard<std::mutex> Guard(Lock);
      raw_string_ostream OS(Errors);
      DiagnosticPrinterRawOStream Printer(OS);
      Info.print(Printer);
      OS << '\n';
    };
    lto::LTO Link(std::move(Config),
                  lto::createInProcessThinBackend(heavyweight_hardware_concurrency(Threads)));
    StringMap<const Symbol *> Definitions;
    for (auto &Module : Modules) {
      for (const auto &Sym : Module->symbols()) {
        if (Sym.isUndefined())
          continue;
        auto &Def = Definitions[Sym.getName()];
        if (!Def || prefer(Sym, *Def))
          Def = &Sym;
      }
    }
    for (auto &Module : Modules) {
      std::vector<lto::SymbolResolution> Resolutions;
      Resolutions.reserve(Module->symbols().size());
      for (const auto &Sym : Module->symbols()) {
        auto &R = Resolutions.emplace_back();
        auto *Def = Definitions.lookup(Sym.getName());
        R.Prevailing = Def == &Sym;
        R.FinalDefinitionInLinkageUnit = Def != nullptr;
        R.VisibleToRegularObj = NativeReferences.contains(Sym.getName());
      }
      if (auto Err = Link.add(std::move(Module), Resolutions))
        return Err;
    }

    unsigned Tasks = Link.getMaxTasks();
    std::vector<SmallString<0>> Generated(Tasks);
    std::vector<std::unique_ptr<MemoryBuffer>> Cached(Tasks);
    auto Cache =
        localCache("Kotlin/Native ThinLTO", "konan", CacheDir,
                   [&](unsigned Task, const Twine &, std::unique_ptr<MemoryBuffer> Buffer) {
                     Cached[Task] = std::move(Buffer);
                   });
    if (!Cache)
      return Cache.takeError();
    auto AddStream = [&](unsigned Task, const Twine &) {
      return std::make_unique<CachedFileStream>(
          std::make_unique<raw_svector_ostream>(Generated[Task]));
    };
    if (auto Err = Link.run(AddStream, *Cache))
      return Err;
    if (!Errors.empty())
      return createStringError(Errors);
    for (unsigned I = 0; I < Cached.size(); ++I) {
      StringRef Bytes = Cached[I] ? Cached[I]->getBuffer() : Generated[I].str();
      if (Bytes.empty())
        continue;
      if (auto Err = writeObject("thin-" + Twine(I) + ".o", Bytes))
        return Err;
    }
    pruneCache(CacheDir, CachePruningPolicy(), Cached);
    return Error::success();
  }
};
}

LLVMErrorRef LLVMKotlinThinLTO(const char **Inputs, unsigned Count, const char *OutputDir,
                               const char *CacheDir, unsigned Threads) {
  LLVMKotlinInitializeTargets();
  ThinLink Link(OutputDir);
  for (unsigned I = 0; I < Count; ++I)
    if (auto Err = Link.addFile(Inputs[I]))
      return wrap(createFileError(Inputs[I], std::move(Err)));
  return wrap(Link.run(CacheDir, Threads));
}
