# Browser source layout

The browser remains part of the Android application. No new UI module or
external consumer contract is introduced.

| File | Responsibility |
| --- | --- |
| BrowserListGrid.kt | Lazy list/grid orchestration, headers and scroll |
| BrowserItemCards.kt | File rows, cards, parent entries and metadata rendering |
| BrowserItemMenus.kt | Contextual actions and menu placement |
| BrowserAccessStates.kt | Empty and access-state presentation |
| BrowserDragSelection.kt | Selection gestures and tracking |
| BrowserDesktopDrag.kt | Host-bound Android drag/drop integration |
| FileActions.kt | Overflow menu and action helper functions |
| FileProperties.kt | Property targets, properties dialog and checksum rows |
| FileExternalActions.kt | Open-with, sharing and external action wiring |

The original Kotlin package and existing callable interfaces are unchanged.
Only declarations previously private to the monolithic file that now cross a
source-file boundary are module-internal. Local file operations, storage
routing, permission handling and browser state remain with their current
owners. This is a source-organization change, not a different browser design.
