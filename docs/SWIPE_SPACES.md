# Swipe Spaces

Enable **Swipe Spaces** in Files and Archives settings. It retains the old Dual
Mode preference key so existing users do not lose their setting. Two physical
spaces use the ordinary browser surface, with no divider, dock, tab button,
or separate modal host. A small noninteractive position badge (1/2 or 2/2)
shares the existing toolbar row and remains visible in search. Swipe left
to move from the first to the second space; swipe right to return (mirrored by the platform in RTL).
The closed navigation drawer uses its normal menu button while the browser
owns horizontal swipes. An open drawer can still be swiped closed.

## State ownership

| Shared | Per space / active-only |
| --- | --- |
| Clipboard, filesystem operations, undo/redo, favorites, common layout/sort and access preferences | Current directory, query, search-open flag, type/quick filters, lazy-list/grid and chip scroll positions |
| Immutable ordinary listing facts may be reused only when the directory, filter and storage-policy inputs match | Selection, folder reveal, progress/confirmation dialogs and paste destination remain bound to the active frame |

The native Compose HorizontalPager owns motion, drag cancellation and fling.
Only a settled page can request a ViewModel handoff. The adjacent page is
read-only during motion, and the toolbar switches only after ownership is
committed. The clipboard bar stays outside the pager, allowing copy/cut in
one folder and paste in the other. A pending paste conflict check, selection or
modal blocks a switch; no operation is retargeted. Returning to a saved
search does not automatically open the keyboard.

Ordinary filesystem changes refresh both visible and inactive listings through
the existing repository; search/filter/navigation operations update only
their own space. Deep content search is single-owner: leaving an in-progress
run stops it, preserving its snapshot until explicit restart or invalidation.
Stopping a scan does not fabricate new results.

The platform screen-reader action provides a non-visual alternative to the
swipe. A closed drawer cannot consume browser paging gestures while enabled.
No Android access rule, permission, or archive-engine behavior is changed.

## Verification

SwipeSpacesInstrumentedTest uses the real BrowserScreen and temporary
app-owned folders, checks swipe navigation and search ownership, blocks
swiping while selection is active, and verifies shared clipboard/paste.
It is part of the existing release gate. The former split geometry tests
were removed because no split UI remains.
