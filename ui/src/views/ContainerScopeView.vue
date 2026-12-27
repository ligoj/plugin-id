<!--
  ScopesView — Container scopes (plugin-id ContainerScopeView).
  Tabs (group / company), small client-side dataset fed to LjDataTable,
  inline create/edit dialog + LjConfirmDialog. Endpoint:
  rest/service/id/container-scope/{group|company}.

  Chrome (header, tabs, search, primary button, dialog, row menu) comes from
  the shared host components (LjPageHeader / LjSegmented / LjSearch / LjButton
  / LjDialog) + the `.lj-surface` token class — so this view carries only its
  own cell styling, not the repeated boilerplate.
-->
<template>
  <div class="scopes lj-surface">
    <LjPageHeader :title="t('containerScope.title')" :subtitle="t('containerScope.subtitle')">
      <template #actions>
        <LjSegmented v-model="activeTab" :options="tabs" />
        <LjSearch v-model="search" :placeholder="t('common.search')" />
        <LjButton v-if="auth.isAllowedApi(SCOPE_API, 'POST')" icon="mdi-plus" @click="openNew">{{ t('containerScope.new') }}</LjButton>
      </template>
    </LjPageHeader>

    <v-alert v-if="error" type="warning" variant="tonal" class="mb-4" rounded="lg">{{ t('containerScope.noProvider') }}</v-alert>
    <v-alert v-if="demoMode" type="info" variant="tonal" density="compact" class="mb-4" rounded="lg">{{ t('containerScope.demoMode') }}</v-alert>

    <LjDataTable v-if="!error" :headers="headers" :items="filteredItems" :items-length="filteredItems.length" :loading="loading"
      item-value="id" filename="container-scopes.csv" @row-click="openEdit">
      <template #cell.name="{ item }">
        <span class="sname">{{ item.name }}</span>
      </template>
      <template #cell.dn="{ item }"><code class="dn">{{ item.dn || '—' }}</code></template>
      <template #cell.locked="{ item }">
        <LjStatus :status="item.locked ? 'warn' : 'ok'"
                  :tooltip="item.locked ? t('user.statusLocked') : t('user.statusActive')" />
      </template>
      <template #actions="{ item }">
        <v-menu v-if="auth.isAllowedApi(SCOPE_API, 'PUT') || auth.isAllowedApi(SCOPE_API, 'DELETE')" location="bottom end">
          <template #activator="{ props }">
            <button class="lj-iconbtn" v-bind="props" :aria-label="t('common.edit')" @click.stop><v-icon size="18">mdi-dots-vertical</v-icon></button>
          </template>
          <div class="lj-popmenu">
            <button v-if="auth.isAllowedApi(SCOPE_API, 'PUT')" @click="openEdit(item)"><v-icon size="18">mdi-pencil</v-icon>{{ t('common.edit') }}</button>
            <div class="sep" />
            <button v-if="auth.isAllowedApi(SCOPE_API, 'DELETE')" class="danger" :disabled="item.locked" @click="!item.locked && startDelete(item)"><v-icon size="18">mdi-delete</v-icon>{{ t('common.delete') }}</button>
          </div>
        </v-menu>
      </template>
    </LjDataTable>

    <!-- Create / edit dialog (shared chrome). -->
    <LjDialog v-model="editDialog" :guard="editForm" :title="readOnly ? t('containerScope.view') : (editTarget?.id ? t('containerScope.edit') : t('containerScope.new'))" :icon="TYPE_ICONS.SCOPE" :max-width="520">
      <v-form ref="formRef" @submit.prevent="save">
        <LjAvailabilityField v-model="editForm.name" v-model:taken="nameTaken" :endpoint="'service/id/container-scope/' + activeTab" :enabled="!editTarget?.id && !demoMode"
          prepend-inner-icon="mdi-form-textbox" :label="t('common.name')" :disabled="readOnly" class="mb-2" autofocus />
        <LigojTextField v-model="editForm.dn" prepend-inner-icon="mdi-file-tree-outline" :label="t('containerScope.dn')" variant="outlined"
          :disabled="readOnly" :rules="[rules.required]" />
        <v-checkbox v-model="editForm.locked" :label="t('containerScope.locked')" :disabled="readOnly" color="primary" density="compact" hide-details />
        <p v-if="editForm.locked" class="locked-note"><v-icon size="14">mdi-alert-outline</v-icon>{{ t('containerScope.lockedHint') }}</p>
      </v-form>
      <!-- Plugin contributions (`editExtension`, target 'container-scope').
           Extra keys written into `editForm` ride along in the save payload. -->
      <component :is="extension" v-for="(extension, i) in extensionComponents" :key="i" :mode="editTarget?.id ? 'edit' : 'create'" :form="editForm" :context="extensionContext" />
      <template #footer="{ close }">
        <!-- Plugin action-bar contributions (`editExtension.footer`). -->
        <component :is="f" v-for="(f, fi) in extensionFooters" :key="'xf' + fi" :mode="editTarget?.id ? 'edit' : 'create'" :form="editForm" :context="extensionContext" />
        <LjButton variant="ghost" @click="close">{{ readOnly ? t('common.close') : t('common.cancel') }}</LjButton>
        <LjButton v-if="!readOnly" icon="mdi-content-save" :loading="saving" @click="save">{{ t('common.save') }}</LjButton>
      </template>
    </LjDialog>

    <LigojConfirmDialog v-model="deleteDialog" :title="t('containerScope.deleteTitle')" :icon="TYPE_ICONS.SCOPE" :confirm-label="t('common.delete')" confirm-color="error" :loading="deleting" @confirm="confirmDelete">
      {{ t('containerScope.deleteConfirmBefore') }}<strong class="text-error">{{ deleteTarget?.name }}</strong>{{ t('containerScope.deleteConfirmAfter') }}
    </LigojConfirmDialog>
  </div>
</template>

<script setup>
import { ref, computed, watch, onMounted } from 'vue'
import { LigojTextField, useApi, useAppStore, useAuthStore, useEditExtensions, useErrorStore, useI18nStore } from '@ligoj/host'
import { TYPE_ICONS } from '../composables/delegateTypes.js'
import { LjDataTable, LjConfirmDialog as LigojConfirmDialog, LjPageHeader, LjButton, LjSearch, LjSegmented, LjDialog, LjAvailabilityField, LjStatus } from '@ligoj/host'

const api = useApi()
const appStore = useAppStore()
const auth = useAuthStore()
// API-permission gates (v-if auth.isAllowedApi) of the actions
const SCOPE_API = 'rest/service/id/container-scope'
const errorStore = useErrorStore()
const i18n = useI18nStore()
const t = i18n.t

const activeTab = ref('group')
const tabs = computed(() => [
  { value: 'group', icon: 'mdi-account-group', label: t('nav.groups') },
  { value: 'company', icon: 'mdi-domain', label: t('nav.companies') },
])

const DEMO_GROUP_SCOPES = [
  { id: 1, name: 'Department', dn: 'ou=Department,dc=demo,dc=com', locked: false },
  { id: 2, name: 'Team', dn: 'ou=Team,dc=demo,dc=com', locked: false },
  { id: 3, name: 'Project', dn: 'ou=Project,dc=demo,dc=com', locked: true },
]
const DEMO_COMPANY_SCOPES = [
  { id: 1, name: 'Organization', dn: 'ou=Organization,dc=demo,dc=com', locked: false },
  { id: 2, name: 'Business Unit', dn: 'ou=BusinessUnit,dc=demo,dc=com', locked: true },
]

const items = ref([])
const loading = ref(false)
const error = ref(null)
const demoMode = ref(false)
const search = ref('')

const filteredItems = computed(() => {
  const q = search.value.trim().toLowerCase()
  if (!q) return items.value
  return items.value.filter((s) => (s.name || '').toLowerCase().includes(q) || (s.dn || '').toLowerCase().includes(q))
})

const headers = computed(() => [
  { label: t('common.name'), key: 'name' },
  { label: t('containerScope.dn'), key: 'dn' },
  { label: t('common.status'), key: 'locked', align: 'center', width: '90px', exportValue: (r) => (r.locked ? t('user.statusLocked') : t('user.statusActive')) },
])

const formRef = ref(null)
const editDialog = ref(false)
const editTarget = ref(null)
const editForm = ref({ name: '', dn: '', locked: false })

// Plugin extension point (`editExtension` feature, target 'container-scope').
const { components: extensionComponents, footers: extensionFooters, apiPath: extensionApiPath, context: extensionContext, prepare: extensionPrepare } = useEditExtensions(
  'container-scope', 'rest/service/id/container-scope',
  () => ({ mode: editTarget.value?.id ? 'edit' : 'create', scope: editTarget.value, type: activeTab.value }))
const saving = ref(false)

// A locked scope is read-only: the dialog opens as a view (no save, fields
// disabled), matching the backend rule that locked scopes can't be mutated.
// So is an existing scope without the API permission to update it.
const readOnly = computed(() => !!editTarget.value?.locked || (!!editTarget.value?.id && !auth.isAllowedApi(SCOPE_API, 'PUT')))
const deleteDialog = ref(false)
const deleteTarget = ref(null)
const deleting = ref(false)

// Set by LjAvailabilityField when the typed scope name already exists (create).
const nameTaken = ref(false)

// The DN is required at creation (backend ContainerScope.dn is @NotNull/@NotBlank).
const rules = { required: (v) => !!v || t('common.required') }

async function loadData() {
  loading.value = true
  error.value = null
  try {
    const data = await api.get(`rest/service/id/container-scope/${activeTab.value}`)
    if (data && !data.code) {
      items.value = Array.isArray(data) ? data : (data.data || [])
      demoMode.value = false
    } else {
      demoMode.value = true
      errorStore.clear()
      items.value = activeTab.value === 'group' ? DEMO_GROUP_SCOPES : DEMO_COMPANY_SCOPES
    }
  } catch {
    demoMode.value = true
    errorStore.clear()
    items.value = activeTab.value === 'group' ? DEMO_GROUP_SCOPES : DEMO_COMPANY_SCOPES
  }
  loading.value = false
}

watch(activeTab, () => { search.value = ''; loadData() })

function openNew() { editTarget.value = null; editForm.value = { name: '', dn: '', locked: false }; editDialog.value = true }
function openEdit(item) { editTarget.value = item; editForm.value = { name: item.name, dn: item.dn || '', locked: !!item.locked }; editDialog.value = true }
function startDelete(item) { deleteTarget.value = item; deleteDialog.value = true }

async function save() {
  if (readOnly.value) { editDialog.value = false; return } // locked → view only
  const { valid } = await formRef.value.validate()
  if (!valid) return
  if (nameTaken.value) return
  if (demoMode.value) { errorStore.push({ message: t('containerScope.demoSave'), status: 0 }); editDialog.value = false; return }
  saving.value = true
  // The REST create/update map to the base `container-scope` path (NOT the
  // `/{type}` GET path → 405); `type` is carried in the body (uppercase enum,
  // derived from the active tab) along with the `locked` flag.
  // Spread the whole form: extension components (`editExtension`) may have
  // written extra keys into it.
  const payload = {
    ...editForm.value,
    type: activeTab.value.toUpperCase(),
  }
  const body = await extensionPrepare(editTarget.value?.id ? { id: editTarget.value.id, ...payload } : payload)
  if (body === false) return // a plugin hook aborted the save
  if (editTarget.value?.id) {
    await api.put(extensionApiPath.value, body)
  } else {
    await api.post(extensionApiPath.value, body)
  }
  saving.value = false
  editDialog.value = false
  loadData()
}

async function confirmDelete() {
  if (demoMode.value) { errorStore.push({ message: t('containerScope.demoDelete'), status: 0 }); deleteDialog.value = false; return }
  deleting.value = true
  await api.del(`rest/service/id/container-scope/${deleteTarget.value.id}`)
  deleting.value = false
  deleteDialog.value = false
  loadData()
}

onMounted(() => {
  appStore.setBreadcrumbs(() => [{ title: t('nav.home'), to: '/' }, { title: t('nav.identity') }, { title: t('containerScope.title') }],
    { refresh: loadData },
  )
  loadData()
})
</script>

<style scoped>
/* View-specific cells only — all chrome lives in the shared host components
   (LjPageHeader / LjSegmented / LjSearch / LjButton / LjDialog) and the
   global `.lj-surface` / `.lj-iconbtn` / `.lj-popmenu` classes. */
.sname { font-weight: 600; }
.locked-note { display: flex; align-items: center; gap: 6px; margin: 6px 0 0 8px; font-size: 12px; color: var(--ink-3); }
.locked-note .v-icon { color: rgb(var(--v-theme-warning-text, var(--v-theme-warning))); }
.dn { font-family: var(--mono); font-size: 12.5px; color: var(--ink-2); }
</style>
