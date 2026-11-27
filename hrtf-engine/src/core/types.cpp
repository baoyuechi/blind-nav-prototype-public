#include "hrtf/types.h"

namespace hrtf {

const char* statusToString(Status s) noexcept {
    switch (s) {
        case Status::Ok:                   return "Ok";
        case Status::ErrInvalidArgument:   return "ErrInvalidArgument";
        case Status::ErrUnsupported:       return "ErrUnsupported";
        case Status::ErrSofaLoadFailed:    return "ErrSofaLoadFailed";
        case Status::ErrBackendInitFailed: return "ErrBackendInitFailed";
        case Status::ErrNotInitialized:    return "ErrNotInitialized";
        case Status::ErrInvalidState:      return "ErrInvalidState";
    }
    return "Unknown";
}

}  // namespace hrtf
