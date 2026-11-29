/** 原生工作台中的独立实例；省略 url 可原样恢复已有页面和登录状态。 */
export interface WebWorkspaceInstance {
  /** 整数 0..15。 */
  instanceId: number;
  /** HTTP(S)；省略时原样恢复，不重载。显式传入不同 URL 会在同一 profile 内导航；没有可恢复状态时必填。 */
  url?: string;
  callbackScheme?: string;
}

export interface WebWorkspaceOptions {
  /** 1..16 个不重复的实例；无法恢复且未提供 url 时批量返回 missingInstanceIds。 */
  instances: WebWorkspaceInstance[];
  /** 放大指定网页；必须属于 instances；省略时显示网格。 */
  focusId?: number;
  columns?: 2 | 3 | 4;
}

export type WebWorkspaceResult =
  | { opened: true; instanceIds: number[]; columns: 2 | 3 | 4; focusId: number }
  | { opened: false; missingInstanceIds: number[] };

export interface WebWorkspaceCommandOptions {
  command: 'refresh' | 'close' | 'delete' | 'reset';
  instanceIds: number[];
}

export interface WebWorkspaceCommandResult {
  command: WebWorkspaceCommandOptions['command'];
  instanceIds: number[];
  /** 旧 Profile 已隔离但仍受系统占用，待后续安全启动清理的实例。 */
  cleanupPendingInstanceIds?: number[];
}

/** 插件为网页工作台实例推送的旁注文字（如接码号码/验证码）；宿主显示在标题旁，点按复制。 */
export interface WebWorkspaceLabelOptions {
  /** 实例编号（0..15）→ 文字；空串表示清除，宿主侧超长截断。 */
  labels: Record<number, string>;
}

export interface WebWorkspaceChanged {
  action: 'opened' | 'refreshed' | 'closed' | 'deleted' | 'focused';
  instanceIds: number[];
  focusId?: number;
  /** 删除/重置的旧资料仍待物理清理；不影响同编号的新隔离实例。 */
  cleanupPendingInstanceIds?: number[];
}
