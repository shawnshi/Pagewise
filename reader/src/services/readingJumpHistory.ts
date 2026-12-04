export interface JumpEntry<T> {
  loc: T
  label: string
}

/**
 * Bounded back/forward jump history for non-linear reading jumps
 * (TOC, search hits, annotations, slider scrubs, internal links).
 */
export class ReadingJumpHistory<T> {
  private readonly backStack: JumpEntry<T>[] = []
  private readonly forwardStack: JumpEntry<T>[] = []
  private readonly maxSize: number
  private readonly isSame: (a: T, b: T) => boolean

  constructor(maxSize = 24, isSame: (a: T, b: T) => boolean = Object.is) {
    this.maxSize = Math.max(1, maxSize)
    this.isSame = isSame
  }

  push(from: JumpEntry<T>): void {
    const top = this.backStack[this.backStack.length - 1]
    if (top && this.isSame(top.loc, from.loc)) return
    this.backStack.push(from)
    if (this.backStack.length > this.maxSize) {
      this.backStack.splice(0, this.backStack.length - this.maxSize)
    }
    this.forwardStack.length = 0
  }

  goBack(current: JumpEntry<T>): JumpEntry<T> | null {
    const target = this.backStack.pop()
    if (!target) return null
    if (!this.isSame(current.loc, target.loc)) {
      this.forwardStack.push(current)
      if (this.forwardStack.length > this.maxSize) {
        this.forwardStack.splice(0, this.forwardStack.length - this.maxSize)
      }
    }
    return target
  }

  goForward(current: JumpEntry<T>): JumpEntry<T> | null {
    const target = this.forwardStack.pop()
    if (!target) return null
    if (!this.isSame(current.loc, target.loc)) {
      this.backStack.push(current)
      if (this.backStack.length > this.maxSize) {
        this.backStack.splice(0, this.backStack.length - this.maxSize)
      }
    }
    return target
  }

  canBack(): boolean {
    return this.backStack.length > 0
  }

  canForward(): boolean {
    return this.forwardStack.length > 0
  }

  peekBack(): JumpEntry<T> | null {
    return this.backStack[this.backStack.length - 1] ?? null
  }

  peekForward(): JumpEntry<T> | null {
    return this.forwardStack[this.forwardStack.length - 1] ?? null
  }

  backCount(): number {
    return this.backStack.length
  }

  forwardCount(): number {
    return this.forwardStack.length
  }

  clear(): void {
    this.backStack.length = 0
    this.forwardStack.length = 0
  }
}
