<template>
  <el-container class="app-container">
    <!-- 左侧菜单 -->
    <el-aside width="220px" class="sidebar">
      <div class="logo">
        <span>🚀 迁移工作台</span>
      </div>
      
      <!-- 店铺列表 -->
      <div class="menu-section" v-if="isLoggedIn && stores.length">
        <div class="menu-title">店铺列表</div>
        <div 
          v-for="s in stores" :key="s.storeId"
          class="store-item" 
          :class="{ active: currentStoreId === s.storeId }"
          @click="selectStore(s)"
        >
          <div class="name">{{ s.storeName || '未命名' }}</div>
          <div class="id">ID: {{ s.storeId }}</div>
        </div>
      </div>
      
      <div class="spacer"></div>
      
      <!-- 用户信息 -->
      <div class="user-section" v-if="isLoggedIn">
        <div class="user-avatar">{{ userInfo?.account?.charAt(0)?.toUpperCase() || 'U' }}</div>
        <div class="user-info">
          <div class="name">{{ userInfo?.account }}</div>
          <div class="role">商家账号</div>
        </div>
      </div>
      <div class="user-section login-btn" v-else @click="showLogin = true">
        <div class="user-avatar guest">?</div>
        <div class="user-info">
          <div class="name">未登录</div>
          <div class="role">点击登录</div>
        </div>
      </div>
    </el-aside>
    
    <!-- 主内容 -->
    <el-container>
      <!-- 顶部栏 -->
      <el-header class="header">
        <div class="header-left">
          <span class="header-title">商品迁移</span>
          <el-tag v-if="currentStoreName" type="success">{{ currentStoreName }}</el-tag>
          <el-tag v-else type="warning">未选择店铺</el-tag>
        </div>
        <div class="header-right">
          <el-button v-if="!isLoggedIn" type="primary" @click="showLogin = true">登录</el-button>
          <el-button v-else text @click="logout">退出登录</el-button>
        </div>
      </el-header>
      
      <!-- 内容区 -->
      <el-main class="main-content">
        <!-- 统计卡片 -->
        <el-row :gutter="20" class="stat-row">
          <el-col :span="6">
            <div class="stat-card warning">
              <div class="label">待处理</div>
              <div class="value">{{ stats.pending }}</div>
            </div>
          </el-col>
          <el-col :span="6">
            <div class="stat-card primary">
              <div class="label">处理中</div>
              <div class="value">{{ stats.processing }}</div>
            </div>
          </el-col>
          <el-col :span="6">
            <div class="stat-card success">
              <div class="label">已完成</div>
              <div class="value">{{ stats.completed }}</div>
            </div>
          </el-col>
          <el-col :span="6">
            <div class="stat-card danger">
              <div class="label">失败</div>
              <div class="value">{{ stats.failed }}</div>
            </div>
          </el-col>
        </el-row>
        
        <!-- 主面板 -->
        <el-row :gutter="20" class="panel-row">
          <!-- 左侧：商品列表+日志 -->
          <el-col :span="16">
            <el-card class="product-card">
              <template #header>
                <div class="card-header">
                  <span>商品列表 ({{ products.length }})</span>
                  <div>
                    <el-button size="small" @click="refreshData">刷新</el-button>
                    <el-button size="small" type="danger" plain @click="clearProducts">清空</el-button>
                  </div>
                </div>
              </template>
              <div v-if="!products.length" class="empty-box">
                <el-empty description="暂无商品，开始任务后将显示在这里" />
              </div>
              <el-table v-else :data="products" size="small" max-height="300">
                <el-table-column prop="id" label="ID" width="70" />
                <el-table-column prop="title" label="商品标题" show-overflow-tooltip />
                <el-table-column prop="price" label="价格" width="100" />
                <el-table-column label="状态" width="100">
                  <template #default="{row}">
                    <el-tag :type="getStatusType(row.status)" size="small">{{ getStatusText(row.status) }}</el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
            
            <!-- 日志 -->
            <el-card class="log-card">
              <template #header>
                <span style="color: #fff;">运行日志</span>
              </template>
              <div class="log-content" ref="logArea">
                <div v-for="(l, i) in logs" :key="i" class="log-line">
                  <span class="log-time">[{{ l.time }}]</span>
                  <span :class="'log-' + l.level">{{ l.message }}</span>
                </div>
              </div>
            </el-card>
          </el-col>
          
          <!-- 右侧：配置 -->
          <el-col :span="8">
            <!-- 分类同步 -->
            <el-card class="config-card">
              <template #header>分类同步</template>
              <div class="category-row">
                <el-button @click="crawlCategories" :loading="crawlingCategories">爬取Manjaro</el-button>
                <el-tag v-if="categoryCount" type="success">{{ categoryCount }} 个</el-tag>
              </div>
              <div class="category-row">
                <el-button type="primary" @click="syncKilimallCategories" :loading="syncingKilimall" :disabled="!isLoggedIn">
                  同步Kilimall
                </el-button>
                <el-tag v-if="kilimallCategoryCount" type="success">{{ kilimallCategoryCount }} 个</el-tag>
              </div>
              <div style="margin-top: 16px; padding-top: 16px; border-top: 1px solid #eee;">
                <el-popconfirm title="确定清空所有数据？" @confirm="clearAllData">
                  <template #reference>
                    <el-button type="danger" plain size="small">清空全部数据</el-button>
                  </template>
                </el-popconfirm>
              </div>
            </el-card>
            
            <!-- 任务配置 -->
            <el-card class="config-card">
              <template #header>任务配置</template>
              <el-form label-position="top" size="small">
                <el-form-item label="处理模式">
                  <el-select v-model="taskMode" style="width: 100%">
                    <el-option value="all" label="全部分类" />
                    <el-option value="search" label="按名称搜索" />
                    <el-option value="excel" label="Excel导入" />
                  </el-select>
                </el-form-item>
                <el-form-item v-if="taskMode === 'search'" label="搜索关键词">
                  <el-input v-model="searchKeyword" placeholder="输入分类名称" />
                </el-form-item>
                <el-form-item v-if="taskMode === 'excel'" label="Excel文件">
                  <el-upload action="#" :auto-upload="false" :show-file-list="false" :on-change="onExcelSelect">
                    <el-button size="small">{{ excelProductCount ? '✓ ' + excelProductCount + ' 个商品' : '选择文件' }}</el-button>
                  </el-upload>
                </el-form-item>
              </el-form>
              <div class="action-buttons">
                <el-button type="primary" @click="startTask" :disabled="!canStartTask || isRunning" :loading="isRunning">
                  {{ isRunning ? '运行中' : '开始任务' }}
                </el-button>
                <el-button type="danger" plain @click="stopTask" :disabled="!isRunning">停止</el-button>
              </div>
            </el-card>
            
            <!-- 素材设置 -->
            <el-card class="config-card">
              <template #header>素材设置</template>
              <el-form label-position="top" size="small">
                <el-form-item label="白底图">
                  <el-upload action="#" :auto-upload="false" :show-file-list="false" :on-change="onWhiteBgSelect" accept="image/*">
                    <el-button size="small">{{ whiteBgFile ? '✓ ' + whiteBgFile : '选择图片' }}</el-button>
                  </el-upload>
                </el-form-item>
                <el-form-item label="视频">
                  <el-upload action="#" :auto-upload="false" :show-file-list="false" :on-change="onVideoSelect" accept="video/*">
                    <el-button size="small">{{ videoFile ? '✓ ' + videoFile : '选择视频' }}</el-button>
                  </el-upload>
                </el-form-item>
                <el-form-item label="WhatsApp图片">
                  <el-upload action="#" :auto-upload="false" :show-file-list="false" :on-change="onWhatsappImgSelect" accept="image/*">
                    <el-button size="small">{{ whatsappImgFile ? '✓ ' + whatsappImgFile : '选择图片' }}</el-button>
                  </el-upload>
                </el-form-item>
                <el-form-item label="属性默认值">
                  <el-input v-model="defaultPropValue" @blur="savePropValue" />
                </el-form-item>
              </el-form>
            </el-card>
          </el-col>
        </el-row>
      </el-main>
    </el-container>
    
    <!-- 登录弹窗 -->
    <el-dialog v-model="showLogin" title="账号登录" width="420px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="账号">
          <el-input v-model="loginForm.username" placeholder="请输入账号" size="large" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input v-model="loginForm.password" type="password" placeholder="请输入密码" size="large" show-password />
        </el-form-item>
        <el-form-item label="验证码">
          <div class="captcha-row">
            <el-input v-model="loginForm.captcha" placeholder="验证码" size="large" @keyup.enter="login" />
            <img v-if="captchaImage" :src="captchaImage" @click="refreshCaptcha" class="captcha-img">
            <el-button v-else @click="refreshCaptcha" size="large">获取</el-button>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="showLogin = false">取消</el-button>
        <el-button type="primary" @click="login" :loading="loginLoading">登录</el-button>
      </template>
    </el-dialog>
  </el-container>
</template>

<script setup>
import { ref, computed, onMounted, nextTick } from 'vue'
import { ElMessage } from 'element-plus'
import axios from 'axios'

// 登录相关
const showLogin = ref(false)
const loginForm = ref({ username: '', password: '', captcha: '' })
const captchaImage = ref('')
const captchaKey = ref('')
const loginLoading = ref(false)
const isLoggedIn = ref(false)
const userInfo = ref(null)

// 店铺
const stores = ref([])
const currentStoreId = ref(null)
const currentStoreName = computed(() => stores.value.find(s => s.storeId === currentStoreId.value)?.storeName || '')

// 分类
const categoryCount = ref(0)
const kilimallCategoryCount = ref(0)
const crawlingCategories = ref(false)
const syncingKilimall = ref(false)

// 任务
const taskMode = ref('all')
const searchKeyword = ref('')
const excelProductCount = ref(0)
const isRunning = ref(false)

// 素材
const whiteBgFile = ref('')
const videoFile = ref('')
const whatsappImgFile = ref('')
const defaultPropValue = ref('Other')

// 数据
const products = ref([])
const logs = ref([])
const logArea = ref(null)

const stats = computed(() => ({
  pending: products.value.filter(p => p.status === 0).length,
  processing: products.value.filter(p => p.status === 1).length,
  completed: products.value.filter(p => p.status === 2).length,
  failed: products.value.filter(p => p.status === -1).length
}))

const canStartTask = computed(() => isLoggedIn.value && currentStoreId.value)

// 工具函数
const addLog = (level, msg) => {
  logs.value.push({ time: new Date().toLocaleTimeString(), level, message: msg })
  if (logs.value.length > 200) logs.value.shift()
  nextTick(() => { if (logArea.value) logArea.value.scrollTop = logArea.value.scrollHeight })
}

const getStatusText = s => ({ 0: '待处理', 1: '处理中', 2: '已完成', '-1': '失败' }[s] || '未知')
const getStatusType = s => ({ 0: 'warning', 1: '', 2: 'success', '-1': 'danger' }[s] || 'info')

// API
const api = axios.create({ baseURL: '/api' })

const refreshCaptcha = async () => {
  try {
    const { data } = await api.get('/captcha')
    if (data.success) {
      captchaImage.value = data.captchaBase64
      captchaKey.value = data.sn
    }
  } catch (e) { addLog('error', '获取验证码失败') }
}

const login = async () => {
  if (!loginForm.value.username || !loginForm.value.password) {
    ElMessage.warning('请输入账号密码')
    return
  }
  loginLoading.value = true
  try {
    const { data } = await api.post('/login', { 
      username: loginForm.value.username,
      password: loginForm.value.password,
      captcha: loginForm.value.captcha
    })
    if (data.success) {
      isLoggedIn.value = true
      userInfo.value = data.userInfo
      stores.value = data.stores || []
      showLogin.value = false
      addLog('success', `登录成功: ${data.userInfo?.account}`)
      if (stores.value.length === 1) selectStore(stores.value[0])
    } else {
      addLog('error', `登录失败: ${data.message}`)
      ElMessage.error(data.message || '登录失败')
      refreshCaptcha()
    }
  } catch (e) {
    addLog('error', '登录请求失败')
    ElMessage.error('登录请求失败')
  }
  loginLoading.value = false
}

const logout = () => {
  isLoggedIn.value = false
  userInfo.value = null
  stores.value = []
  currentStoreId.value = null
  addLog('info', '已退出')
}

const selectStore = async (store) => {
  try {
    const { data } = await api.post('/login/store', { storeId: store.storeId })
    if (data.success) {
      currentStoreId.value = store.storeId
      addLog('success', `已选择: ${store.storeName}`)
    } else {
      addLog('error', `选择店铺失败: ${data.message}`)
    }
  } catch (e) { addLog('error', '选择店铺失败') }
}

const crawlCategories = async () => {
  crawlingCategories.value = true
  addLog('info', '爬取Manjaro分类...')
  try {
    const { data } = await api.post('/categories/crawl')
    if (data.success) {
      categoryCount.value = data.count || 0
      addLog('success', `完成: ${categoryCount.value} 个`)
    } else addLog('error', `失败: ${data.message}`)
  } catch (e) { addLog('error', '爬取失败') }
  crawlingCategories.value = false
}

const syncKilimallCategories = async () => {
  syncingKilimall.value = true
  addLog('info', '同步Kilimall分类...')
  try {
    const { data } = await api.post('/categories/kilimall/sync')
    if (data.success) {
      kilimallCategoryCount.value = data.count || 0
      addLog('success', `完成: ${kilimallCategoryCount.value} 个`)
    } else addLog('error', `失败: ${data.message}`)
  } catch (e) { addLog('error', '同步失败') }
  syncingKilimall.value = false
}

const startTask = async () => {
  let url = '/task/start'
  let body = { mode: taskMode.value }
  
  if (taskMode.value === 'search') {
    body.keyword = searchKeyword.value
  } else if (taskMode.value === 'excel') {
    url = '/task/excel/start'
    body = {}
  }
  
  isRunning.value = true
  addLog('info', '启动任务...')
  try {
    const { data } = await api.post(url, body)
    if (data.success) {
      addLog('success', '任务已启动')
      startPolling()
    } else {
      isRunning.value = false
      addLog('error', `失败: ${data.message}`)
    }
  } catch (e) {
    isRunning.value = false
    addLog('error', '启动失败')
  }
}

const stopTask = async () => {
  try {
    // 根据当前模式选择停止API
    const url = taskMode.value === 'excel' ? '/task/excel/stop' : '/task/stop'
    const { data } = await api.post(url)
    if (data.success) {
      isRunning.value = false
      addLog('warning', '任务已停止')
    }
  } catch (e) { addLog('error', '停止失败') }
}

const uploadFile = async (file, url) => {
  const fd = new FormData()
  fd.append('file', file)
  try {
    const { data } = await api.post(url, fd)
    return data.success
  } catch (e) { return false }
}

const onWhiteBgSelect = async (file) => {
  if (await uploadFile(file.raw, '/settings/whitebg')) {
    whiteBgFile.value = file.name
    addLog('success', '白底图已设置')
  }
}

const onVideoSelect = async (file) => {
  if (await uploadFile(file.raw, '/settings/video')) {
    videoFile.value = file.name
    addLog('success', '视频已设置')
  }
}

const onWhatsappImgSelect = async (file) => {
  if (await uploadFile(file.raw, '/settings/whatsappimg')) {
    whatsappImgFile.value = file.name
    addLog('success', 'WhatsApp图片已设置')
  }
}

const onExcelSelect = async (file) => {
  const fd = new FormData()
  fd.append('file', file.raw)
  try {
    const { data } = await api.post('/kilimall/import', fd)
    if (data.success) {
      excelProductCount.value = data.total || 0
      addLog('success', `Excel: ${excelProductCount.value} 个商品`)
    } else {
      addLog('error', `Excel解析失败: ${data.message}`)
    }
  } catch (e) { addLog('error', 'Excel上传失败') }
}

const savePropValue = async () => {
  try {
    await api.post('/settings/propvalue', { value: defaultPropValue.value })
  } catch (e) {}
}

const refreshData = async () => {
  try {
    const { data } = await api.get('/products')
    if (data.success) products.value = data.data || []
  } catch (e) {}
}

const clearProducts = async () => {
  try {
    const { data } = await api.delete('/data/products')
    if (data.success) {
      products.value = []
      addLog('info', '商品已清空')
    }
  } catch (e) {}
}

const clearAllData = async () => {
  try {
    const { data } = await api.delete('/data/all')
    if (data.success) {
      products.value = []
      categoryCount.value = 0
      kilimallCategoryCount.value = 0
      addLog('info', '所有数据已清空')
      ElMessage.success('数据已清空')
    }
  } catch (e) { addLog('error', '清空失败') }
}

// 轮询
let pollTimer = null
const startPolling = () => {
  if (pollTimer) return
  pollTimer = setInterval(async () => {
    await refreshData()
    try {
      const { data } = await api.get('/task/status')
      if (data.data?.running === false) {
        isRunning.value = false
        stopPolling()
        addLog('info', '任务完成')
      }
    } catch (e) {}
  }, 2000)
}
const stopPolling = () => {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null }
}

// 初始化
onMounted(async () => {
  addLog('info', '系统初始化...')
  refreshCaptcha()
  
  try {
    const { data } = await api.get('/login/status')
    if (data.loggedIn) {
      isLoggedIn.value = true
      userInfo.value = data.userInfo
      stores.value = data.stores || []
      currentStoreId.value = data.storeId
      addLog('success', '已恢复登录')
    }
  } catch (e) {}
  
  try {
    const { data: manjaroData } = await api.get('/categories/manjaro')
    if (manjaroData.success) {
      categoryCount.value = manjaroData.total || 0
    }
    const { data: kilimallData } = await api.get('/categories/kilimall')
    if (kilimallData.success) {
      kilimallCategoryCount.value = kilimallData.total || 0
    }
  } catch (e) {}
  
  await refreshData()
  addLog('success', '初始化完成')
})
</script>

<style scoped>
.app-container {
  height: 100vh;
}

/* 侧边栏 */
.sidebar {
  background: linear-gradient(180deg, #001529 0%, #002140 100%);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.logo {
  height: 64px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-bottom: 1px solid rgba(255,255,255,0.1);
}

.logo span {
  color: #fff;
  font-size: 18px;
  font-weight: 600;
}

.menu-section {
  padding: 16px 12px;
  overflow-y: auto;
}

.menu-title {
  color: rgba(255,255,255,0.45);
  font-size: 12px;
  padding: 8px 12px;
  text-transform: uppercase;
}

.store-item {
  padding: 10px 12px;
  margin: 6px 0;
  background: rgba(255,255,255,0.04);
  border-radius: 6px;
  cursor: pointer;
  transition: all 0.2s;
}

.store-item:hover {
  background: rgba(255,255,255,0.08);
}

.store-item.active {
  background: rgba(24,144,255,0.3);
  border-left: 3px solid #1890ff;
}

.store-item .name {
  color: rgba(255,255,255,0.85);
  font-size: 13px;
}

.store-item .id {
  color: rgba(255,255,255,0.45);
  font-size: 11px;
  margin-top: 2px;
}

.spacer {
  flex: 1;
}

.user-section {
  padding: 16px;
  border-top: 1px solid rgba(255,255,255,0.06);
  display: flex;
  align-items: center;
  gap: 12px;
}

.login-btn {
  cursor: pointer;
}

.user-avatar {
  width: 40px;
  height: 40px;
  background: linear-gradient(135deg, #1890ff, #36cfc9);
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #fff;
  font-weight: 600;
}

.user-avatar.guest {
  background: #ff4d4f;
}

.user-info .name {
  color: #fff;
  font-size: 14px;
}

.user-info .role {
  color: rgba(255,255,255,0.45);
  font-size: 12px;
}

/* 头部 */
.header {
  background: #fff;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 24px;
  box-shadow: 0 1px 4px rgba(0,21,41,0.08);
}

.header-title {
  font-size: 18px;
  font-weight: 500;
  margin-right: 16px;
}

/* 主内容 */
.main-content {
  background: #f0f2f5;
  padding: 24px;
}

.stat-row {
  margin-bottom: 24px;
}

.stat-card {
  background: #fff;
  border-radius: 8px;
  padding: 24px;
}

.stat-card .label {
  color: #00000073;
  font-size: 14px;
  margin-bottom: 8px;
}

.stat-card .value {
  font-size: 30px;
  font-weight: 600;
}

.stat-card.warning .value { color: #faad14; }
.stat-card.primary .value { color: #1890ff; }
.stat-card.success .value { color: #52c41a; }
.stat-card.danger .value { color: #ff4d4f; }

.panel-row {
  height: calc(100vh - 250px);
}

.product-card {
  margin-bottom: 16px;
}

.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.empty-box {
  padding: 40px 0;
}

/* 日志 */
.log-card {
  background: #141414;
}

.log-card :deep(.el-card__header) {
  background: #1f1f1f;
  border-bottom: 1px solid #303030;
}

.log-card :deep(.el-card__body) {
  padding: 0;
}

.log-content {
  height: 150px;
  overflow-y: auto;
  padding: 12px 16px;
  font-family: 'Monaco', 'Menlo', 'Consolas', monospace;
  font-size: 12px;
  line-height: 1.8;
}

.log-line {
  color: #ffffffa6;
}

.log-time {
  color: #ffffff45;
  margin-right: 12px;
}

.log-info { color: #91d5ff; }
.log-success { color: #95de64; }
.log-warning { color: #ffd666; }
.log-error { color: #ff7875; }

/* 配置卡片 */
.config-card {
  margin-bottom: 16px;
}

.category-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.action-buttons {
  display: flex;
  gap: 12px;
  margin-top: 16px;
}

.action-buttons .el-button {
  flex: 1;
}

/* 验证码 */
.captcha-row {
  display: flex;
  gap: 12px;
}

.captcha-row .el-input {
  flex: 1;
}

.captcha-img {
  height: 40px;
  border-radius: 4px;
  cursor: pointer;
}
</style>
