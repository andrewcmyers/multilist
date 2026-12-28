// A dialog that asks the user something for the store: a message, perhaps a list, text fields,
// and buttons. Cancel, or swiping the sheet away, answers nil.

import SwiftUI

struct DialogSheet: View {
    @Environment(Store.self) private var store
    let dialog: Dialog
    @State private var values: [String: String] = [:]
    @FocusState private var focus: String?

    var body: some View {
        NavigationStack {
            Form {
                let message = dialog.live?(values) ?? dialog.message
                if !message.isEmpty {
                    Section { Text(message).textSelection(.enabled) }
                }
                if !dialog.list.isEmpty {
                    Section {
                        ForEach(Array(dialog.list.enumerated()), id: \.offset) { Text($0.element) }
                    }
                }
                if !dialog.fields.isEmpty {
                    Section {
                        ForEach(dialog.fields, id: \.name) { field($0) }
                    }
                }
                if let shared = dialog.shared {
                    Section {
                        ShareLink(item: shared) { Label("Send link…", systemImage: "square.and.arrow.up") }
                    }
                }
                let others = dialog.choices.filter { !$0.primary }
                if !others.isEmpty {
                    Section {
                        ForEach(others, id: \.value) { choice in
                            Button(choice.label, role: choice.destructive ? .destructive : nil) { answer(choice) }
                        }
                    }
                }
            }
            .navigationTitle(dialog.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { store.close(dialog, nil) }
                }
                if let primary {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(primary.label, role: primary.destructive ? .destructive : nil) { answer(primary) }
                            .bold()
                    }
                }
            }
        }
        .presentationDetents(dialog.fields.isEmpty && dialog.list.count < 4 ? [.medium, .large] : [.large])
        .onAppear {
            for field in dialog.fields { values[field.name] = field.value }
            focus = dialog.fields.first(where: { $0.value.isEmpty })?.name ?? dialog.fields.first?.name
        }
        .onDisappear { store.close(dialog, nil) }
    }

    private var primary: Choice? { dialog.choices.first { $0.primary } }

    private func answer(_ choice: Choice) {
        store.close(dialog, Answer(choice: choice.value, values: values))
    }

    private func binding(_ name: String) -> Binding<String> {
        Binding(get: { values[name] ?? "" }, set: { values[name] = $0 })
    }

    /// Move to the next field, or answer with the primary choice after the last one.
    private func submit(_ field: Field) {
        if let index = dialog.fields.firstIndex(where: { $0.name == field.name }), index + 1 < dialog.fields.count {
            focus = dialog.fields[index + 1].name
        } else if let primary {
            answer(primary)
        }
    }

    @ViewBuilder
    private func field(_ field: Field) -> some View {
        let isLast = dialog.fields.last?.name == field.name
        Group {
            switch field.kind {
            case .password, .newPassword:
                SecureField(field.label, text: binding(field.name))
                    .textContentType(field.kind == .password ? .password : .newPassword)
            case .email:
                TextField(field.label, text: binding(field.name))
                    .textContentType(.username)
                    .keyboardType(.emailAddress)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            case .code:
                TextField(field.label, text: binding(field.name))
                    .textContentType(.oneTimeCode)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            case .url:
                TextField(field.label, text: binding(field.name))
                    .textContentType(.URL)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            case .text:
                TextField(field.label, text: binding(field.name))
            }
        }
        .focused($focus, equals: field.name)
        .submitLabel(isLast ? .done : .next)
        .onSubmit { submit(field) }
    }
}
