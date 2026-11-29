package dev.brahmkshatriya.echo.ui.extensions.login

import dev.brahmkshatriya.echo.common.models.User
import dev.brahmkshatriya.echo.extensions.ExtensionLoader

/**
 * [2026-11-28] EDITING A SAVED ACCOUNT: OPT-IN, PER ACCOUNT, AND NEVER FOR DEEZER.
 *
 * The contract, for an extension that wants an Edit action on its saved accounts (LoginUserListBottomSheet's ⋮ menu):
 * - DECLARE: the User the extension returns from onLogin carries [GLADIX_EDIT_FORM] in its extras, set to the key of the
 *   LoginClient.CustomInput form that edits it. No key, no Edit: every extension that does not write it, which today is
 *   every extension, keeps the sheet exactly as it was.
 * - PREFILL: each field of that form is filled from the saved account's extras under the FIELD'S OWN KEY. A field the
 *   extras do not hold starts empty.
 * - PASSWORDS (InputField.Type.Password): never put on screen. The field starts empty with a "kept" helper line, and an
 *   empty field sends the saved value, so Save with nothing typed keeps the password.
 * - SUBMIT: onLogin(formKey, fields + [GLADIX_EDIT_OF] = the edited account's id), the normal login call with one key more.
 * - RESULT: the FIRST returned user replaces the edited entry (LoginViewModel.afterEdit, which onCustomTextInputSubmit calls instead of afterLogin); a changed id
 *   deletes the old entry. If the edited account was current it stays current, written as a switch is; if not, the
 *   current account is put back into the live session, since onLogin may have loaded the edited one there.
 *   A failed or empty login changes nothing saved and also puts the current account back.
 *
 * Deezer is excluded by id as well ([canEdit]), not only by not declaring it: its login lockout (1108) and the
 * 2026-11-13/14 account-sheet rules keep its sheet unchanged whatever its users carry.
 * The 1178 relabel (ExtensionLoader.relabel) is untouched: it still merges with the stored extras winning, so after an
 * edit it keeps the edited values.
 */
object AccountEdit {
    const val GLADIX_EDIT_FORM = "gladix_edit_form"
    const val GLADIX_EDIT_OF = "gladix_edit_of"

    fun User.editForm(extensionId: String?): String? =
        if (extensionId == ExtensionLoader.DEEZER_ID) null
        else extras[GLADIX_EDIT_FORM]?.takeIf { it.isNotBlank() }

    fun User.canEdit(extensionId: String?) = editForm(extensionId) != null
}
