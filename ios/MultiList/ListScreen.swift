// The app's one screen: the current item's children, then its note and due date, the controls
// for adding and changing items, and the menu. Opening an item shows its children here, and Up
// (or swiping from the left edge) goes back to its parent.

import SwiftUI
import UniformTypeIdentifiers

struct ListScreen: View {
    @Environment(Store.self) private var store

    var body: some View {
        @Bindable var store = store
        NavigationStack {
            ScrollViewReader { scroller in
                List {
                    if !store.drafts.isEmpty {
                        Button { Task { await store.reviewDrafts() } } label: {
                            Label(store.drafts.count == 1 ? "The server rejected a shared edit. Review it."
                                : "The server rejected \(store.drafts.count) shared edits. Review them.",
                                systemImage: "exclamationmark.triangle")
                        }
                        .foregroundStyle(Color("Late"))
                    }
                    Section {
                        ForEach(store.rows, id: \.key) { RowView(row: $0) }
                        if store.rows.isEmpty {
                            Text(store.view.folder ? "Lists you share, and shared items you add here, appear here on every device you sign in to." : "No items yet.")
                                .foregroundStyle(.secondary)
                        }
                    }
                    // The note and due date are used less often than the items, so they come after them.
                    if !store.view.isRoot && !store.view.folder { DetailsSection() }
                }
                .listStyle(.plain)
                .onChange(of: store.view.id) { left, _ in
                    // After going up, as in the Android app, the item just left is in view.
                    if store.rows.contains(where: { $0.id == left }) { scroller.scrollTo(left, anchor: .center) }
                }
                .onChange(of: store.rows.first(where: { $0.found })?.key) { _, found in
                    // The item that a search found is in view.
                    if let found { scroller.scrollTo(found, anchor: .center) }
                }
                .refreshable { await store.sync(manual: true) }
                .simultaneousGesture(edgeSwipe)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { toolbar }
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    VStack(spacing: 0) {
                        if let selection = store.view.selection { SelectionBar(selection: selection) }
                        // Shared holds only shared items, so no new item is added to it here.
                        if !store.view.folder { NewItemBar() }
                    }
                }
                .overlay(alignment: .top) { MessagesView() }
            }
        }
        .sheet(item: $store.dialog) { DialogSheet(dialog: $0) }
        .sheet(item: $store.exported) { ActivityView(url: $0.url) }
        .fileImporter(isPresented: $store.importing, allowedContentTypes: [.json, .data]) { result in
            switch result {
            case .success(let url): Task { await store.importFile(url) }
            case .failure(let error): store.warn(error.localizedDescription)
            }
        }
    }

    /// Swiping right from the left edge goes up, as Back does elsewhere in iOS.
    private var edgeSwipe: some Gesture {
        DragGesture(minimumDistance: 30).onEnded { drag in
            if !store.view.isRoot && drag.startLocation.x < 40 && drag.translation.width > 80
                && abs(drag.translation.height) < abs(drag.translation.width) / 2 {
                store.up()
            }
        }
    }

    @ToolbarContentBuilder
    private var toolbar: some ToolbarContent {
        let view = store.view
        if !view.isRoot {
            ToolbarItem(placement: .topBarLeading) {
                Button { store.up() } label: { Label("Up", systemImage: "chevron.backward") }
            }
        }
        ToolbarItem(placement: .principal) {
            Text(view.isRoot ? "MultiList" : view.title)
                .font(.headline)
                .lineLimit(1)
                .padding(.horizontal, view.selected ? 6 : 0)
                .background(view.selected ? Color("Selected") : .clear, in: RoundedRectangle(cornerRadius: 4))
        }
        ToolbarItemGroup(placement: .topBarTrailing) {
            Button { Task { await store.search() } } label: { Label("Find items", systemImage: "magnifyingglass") }
            // The toggles are in the color of things to do when they are on.
            Button { store.toggleShowSubitems() } label: {
                Label {
                    Text(view.showSubitems ? "Collapse" : "Expand")
                } icon: {
                    ExpandArrows()
                        .stroke(style: StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
                        .frame(width: 22, height: 22)
                }
                .foregroundStyle(view.showSubitems ? Color("Incomplete") : Color.secondary)
            }
            Button { store.toggleShowCompleted() } label: {
                Label(view.showCompleted ? "Hide completed" : "Show completed", systemImage: "checkmark.square")
                    .foregroundStyle(view.showCompleted ? Color("Incomplete") : Color.secondary)
            }
            Menu { menu } label: { Label("Menu", systemImage: "ellipsis.circle") }
        }
    }

    @ViewBuilder
    private var menu: some View {
        let view = store.view
        Section {
            Toggle(isOn: Binding(get: { view.sort == "name" }, set: { _ in store.sortByName() })) {
                Label("Sort by name", systemImage: "textformat")
            }
            Toggle(isOn: Binding(get: { view.sort == "date" }, set: { _ in store.sortByDate() })) {
                Label("Sort by date", systemImage: "calendar")
            }
            Button { store.selectAll() } label: { Label("Select all", systemImage: "checkmark.circle") }
        }
        Section {
            if !store.view.folder {
                Button { store.commitEdits(); store.importing = true } label: { Label("Import…", systemImage: "square.and.arrow.down") }
            }
            Button { store.exportFile() } label: { Label("Export…", systemImage: "square.and.arrow.up") }
        }
        Section {
            if !store.view.folder {
                Button { Task { await store.publish() } } label: { Label("Share list…", systemImage: "person.2") }
                Button { Task { await store.attach() } } label: { Label("Open shared list…", systemImage: "link") }
            }
            Button { Task { await store.sync(manual: true) } } label: {
                Label("Sync shared lists", systemImage: "arrow.triangle.2.circlepath")
            }
            Button { Task { await store.showAccount() } } label: { Label("Account…", systemImage: "person.crop.circle") }
            if !store.drafts.isEmpty {
                Button { Task { await store.reviewDrafts() } } label: {
                    Label("Review shared edits…", systemImage: "exclamationmark.triangle")
                }
            }
            if store.server != nil {
                Button(role: .destructive) { Task { await store.disconnect() } } label: {
                    Label("Disconnect from server…", systemImage: "xmark.icloud")
                }
            }
        }
    }
}

/// One child of the current item.
/// Four arrows pointing out diagonally from the center: the icon of showing a list as an outline.
private struct ExpandArrows: Shape {
    func path(in rect: CGRect) -> Path {
        // Drawn on a grid of 24 units, as in the web app's icon.
        let unit = min(rect.width, rect.height) / 24
        let left = rect.midX - 12 * unit, top = rect.midY - 12 * unit
        func point(_ x: CGFloat, _ y: CGFloat) -> CGPoint { CGPoint(x: left + x * unit, y: top + y * unit) }
        var path = Path()
        for (x, y) in [(4.0, 4.0), (20.0, 4.0), (4.0, 20.0), (20.0, 20.0)] {
            let dx: CGFloat = x < 12 ? 1 : -1, dy: CGFloat = y < 12 ? 1 : -1
            path.move(to: point(12 - 2 * dx, 12 - 2 * dy))
            path.addLine(to: point(x, y))
            path.move(to: point(x + 5 * dx, y))
            path.addLine(to: point(x, y))
            path.addLine(to: point(x, y + 5 * dy))
        }
        return path
    }
}

private struct RowView: View {
    @Environment(Store.self) private var store
    let row: CoreRow
    @FocusState private var focused: Bool

    var body: some View {
        @Bindable var store = store
        HStack(spacing: 12) {
            if row.folder {
                // Shared, which shows the user's shared lists, has a folder in place of a check box.
                Button { store.open(row) } label: {
                    Image(systemName: "folder")
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(Color("Incomplete"))
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("Open \(row.name)")
            } else {
                Button { store.tap(row) } label: {
                    // What is left to do stands out in cyan, or red if late, as in the Android app; what is done is gray.
                    Image(systemName: row.completed ? "checkmark.square.fill" : "square")
                        .font(.title2.weight(row.completed ? .regular : .semibold))
                        .foregroundStyle(row.completed ? Color.secondary : row.late ? Color("Late") : Color("Incomplete"))
                }
                .buttonStyle(.borderless)
                .accessibilityLabel((row.hasIncompleteKids ? "Open \(row.name)" : row.completed ? "Reopen \(row.name)" : "Complete \(row.name)")
                    + (row.oneShot ? ", removed when complete" : ""))
            }

            if store.editing == row.key {
                TextField("Name", text: $store.nameDraft)
                    .focused($focused)
                    .submitLabel(.done)
                    .onSubmit { store.commitEdits() }
                    .onAppear { focused = true }
                    .onChange(of: focused) { _, now in if !now { store.commitEdits() } }
            } else {
                // As in the original app, the name acts like the check box; the arrow opens the item.
                Button { store.tap(row) } label: {
                    HStack {
                        nameText
                            .fontWeight(row.folder ? .semibold : nil)
                            .foregroundStyle(row.completed ? .secondary : .primary)
                            .multilineTextAlignment(.leading)
                        Spacer(minLength: 4)
                        // An item whose items an earlier row shows says so instead of showing them again.
                        if row.repeated {
                            Text("shown above").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                // The check box, which VoiceOver reads with the name, does the same.
                .accessibilityHidden(true)
            }
            // Every item opens, to show or add its children. The arrow stands out when some are incomplete.
            Button { store.open(row) } label: {
                Image(systemName: "chevron.forward.circle")
                    .symbolVariant(row.opensIncomplete ? .fill : .none)
                    .font(.title2)
                    .foregroundStyle(row.opensIncomplete ? Color("Incomplete") : Color.secondary.opacity(0.6))
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("Open \(row.name)")
        }
        // An item under another list in the outline is indented by its depth.
        .padding(.leading, CGFloat(row.depth) * 24)
        .listRowBackground(row.selected ? Color("Selected") : row.found ? Color("Incomplete").opacity(0.25) : nil)
        .swipeActions(edge: .trailing) {
            if !row.folder { rowActions }
        }
        .contextMenu {
            if !row.folder {
                Button { store.startEditing(row) } label: { Label("Edit", systemImage: "pencil") }
                Button { store.toggleSelected(row) } label: {
                    Label(row.selected ? "Deselect" : "Select", systemImage: row.selected ? "circle" : "checkmark.circle")
                }
                Button(role: .destructive) { store.remove(row) } label: { Label("Remove", systemImage: "trash") }
            }
        }
    }

    /// What swiping a row offers. Not role: .destructive, which would remove the row before the core decides, perhaps after asking.
    @ViewBuilder private var rowActions: some View {
        Button { store.remove(row) } label: { Label("Remove", systemImage: "trash") }
            .tint(.red)
        Button { store.toggleSelected(row) } label: {
            Label(row.selected ? "Deselect" : "Select", systemImage: row.selected ? "circle" : "checkmark.circle")
        }
        .tint(.orange)
        Button { store.startEditing(row) } label: { Label("Edit", systemImage: "pencil") }
            .tint(.blue)
    }
}

extension RowView {
    /// The name, struck out when complete, and for a one-shot item, which is removed when
    /// complete, a small raised ①, like the +1 that adds one.
    fileprivate var nameText: Text {
        // Only children share their parent's row, their names joined.
        let name = Text(elements(row.names).map { $0 as String }.joined(separator: " : ")).strikethrough(row.completed)
        guard row.oneShot else { return name }
        return name + Text(" ") + Text(Image(systemName: "1.circle"))
            .font(.caption2)
            .baselineOffset(7)
            .foregroundColor(.secondary)
    }
}

/// The current item's note, its annotations, and due date, and when its descendants are due.
private struct DetailsSection: View {
    @Environment(Store.self) private var store
    @FocusState private var noteFocused: Bool

    var body: some View {
        let view = store.view
        Section {
            TextField("Note", text: Binding(get: { store.noteDraft ?? view.note }, set: { store.noteDraft = $0 }), axis: .vertical)
                .lineLimit(1...6)
                .focused($noteFocused)
                .onChange(of: noteFocused) { _, now in if !now { store.commitEdits() } }
            // Annotations, information about the item that is not checked off, open to show more.
            ForEach(store.annotations, id: \.key) { annotation in
                Button { store.open(annotation) } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(annotation.name)
                        if !annotation.note.isEmpty { Text(annotation.note).font(.footnote) }
                    }
                    .foregroundStyle(Color("Annotation"))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Annotation: \(annotation.name)")
            }
            if view.showDue {
                if let due = date(view.due) {
                    HStack {
                        DatePicker("Due", selection: Binding(get: { due }, set: { store.setDue($0) }))
                        Button { store.setDue(nil) } label: { Label("Clear due date", systemImage: "xmark.circle.fill") }
                            .labelStyle(.iconOnly)
                            .buttonStyle(.borderless)
                            .foregroundStyle(.secondary)
                    }
                } else {
                    Button { store.setDue(Self.tomorrowMorning()) } label: { Label("Add a due date", systemImage: "calendar.badge.plus") }
                }
            }
            ForEach([view.firstDue, view.lastDue].compactMap { $0 }, id: \.label) { note in
                Text("\(note.label): \(note.name), \(note.date)")
                    .font(.footnote)
                    .foregroundStyle(note.late ? Color("Late") : .secondary)
            }
        }
    }

    /// The due date to start from: 9 in the morning tomorrow.
    private static func tomorrowMorning() -> Date {
        let calendar = Calendar.current
        let tomorrow = calendar.date(byAdding: .day, value: 1, to: Date()) ?? Date()
        return calendar.date(bySettingHour: 9, minute: 0, second: 0, of: tomorrow) ?? tomorrow
    }
}

/// What to do with the selected items.
private struct SelectionBar: View {
    @Environment(Store.self) private var store
    let selection: String

    var body: some View {
        HStack {
            Text("Selected: \(selection)")
                .lineLimit(1)
            Spacer()
            Button("Add here") { store.paste() }
                .buttonStyle(.borderedProminent)
            Menu {
                Button { store.setSelectedCompleted(true) } label: { Label("Complete", systemImage: "checkmark.square") }
                Button { store.setSelectedCompleted(false) } label: { Label("Reopen", systemImage: "square") }
                Button(role: .destructive) { store.removeSelected() } label: { Label("Remove from here", systemImage: "trash") }
                Button { store.clearSelection() } label: { Label("Clear selection", systemImage: "xmark") }
            } label: {
                Label("More", systemImage: "ellipsis.circle").labelStyle(.iconOnly).font(.title3)
            }
        }
        .padding(.horizontal)
        .padding(.vertical, 8)
        .background(Color("Selected"))
    }
}

/**
 * The box for adding items. +∞ adds an item that stays when completed, and +1 a one-shot item,
 * removed when completed. Either with an empty box chooses the kind that Return adds.
 */
private struct NewItemBar: View {
    @Environment(Store.self) private var store
    @State private var name = ""
    @State private var oneShot = false
    @FocusState private var focused: Bool

    var body: some View {
        HStack(spacing: 8) {
            TextField(oneShot ? "New one-shot item" : "New item", text: $name)
                .focused($focused)
                .submitLabel(.next)
                .onSubmit { add(oneShot: oneShot) }
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 8))
            Button { add(oneShot: false) } label: { Text("+∞").frame(minWidth: 30) }
                .buttonStyle(.bordered)
                .tint(oneShot ? .secondary : .accentColor)
                .accessibilityLabel("Add item")
            Button { add(oneShot: true) } label: { Text("+1").frame(minWidth: 30) }
                .buttonStyle(.bordered)
                .tint(oneShot ? .accentColor : .secondary)
                .accessibilityLabel("Add one-shot item")
        }
        .padding(.horizontal)
        .padding(.vertical, 8)
        .background(.bar)
    }

    private func add(oneShot kind: Bool) {
        let text = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty {
            oneShot = kind
            focused = true
            return
        }
        Task {
            if await store.newItem(text, oneShot: kind) {
                name = ""
                oneShot = false
            }
            // Keep the keyboard up to add the next item.
            focused = true
        }
    }
}

/// The messages over the list: warnings, which stay until dismissed, and notices.
private struct MessagesView: View {
    @Environment(Store.self) private var store

    var body: some View {
        VStack(spacing: 6) {
            ForEach(store.messages) { message in
                HStack(alignment: .top) {
                    Text(message.text)
                        .font(.callout)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Button { store.dismiss(message) } label: { Label("Dismiss", systemImage: "xmark") }
                        .labelStyle(.iconOnly)
                        .buttonStyle(.borderless)
                        .foregroundStyle(.secondary)
                }
                .padding(10)
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 10))
                .overlay(RoundedRectangle(cornerRadius: 10).stroke(message.warning ? Color("Late") : .clear))
                .transition(.move(edge: .top).combined(with: .opacity))
            }
        }
        .padding(.horizontal)
        .padding(.top, 4)
    }
}

/// The system's sheet for saving or sending a file.
private struct ActivityView: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [url], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
