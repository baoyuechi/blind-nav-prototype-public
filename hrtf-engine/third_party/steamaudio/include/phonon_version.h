/*
 *  Copyright 2017-2023 Valve Corporation.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  出自 Steam Audio SDK 4.8.1（fmod/include/phonon/phonon_version.h）。
 *  官方 include/phonon.h 本身不定义 STEAMAUDIO_VERSION，故随包保留本头文件。
 */

#ifndef IPL_PHONON_VERSION_H
#define IPL_PHONON_VERSION_H

#ifndef STEAMAUDIO_VERSION_MAJOR
#define STEAMAUDIO_VERSION_MAJOR 4
#endif
#ifndef STEAMAUDIO_VERSION_MINOR
#define STEAMAUDIO_VERSION_MINOR 8
#endif
#ifndef STEAMAUDIO_VERSION_PATCH
#define STEAMAUDIO_VERSION_PATCH 1
#endif
#ifndef STEAMAUDIO_VERSION
/* 与官方定义等价（0x00040801），不引用 IPLuint32，保证可独立包含。 */
#define STEAMAUDIO_VERSION       0x00040801u
#endif

#endif  /* IPL_PHONON_VERSION_H */
