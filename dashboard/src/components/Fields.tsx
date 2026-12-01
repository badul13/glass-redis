import type { ReactNode } from 'react'
import { COLUMN_GLOSS, FIELD_GLOSS } from '../glossary'

export type Field = [name: string, value: ReactNode, tone?: 'dim' | 'warn' | 'err']

/** 표 머리 - 이름 아래 한글 설명 */
export function Column({ name, num }: { name: string; num?: boolean }) {
  return (
    <th className={num ? 'num' : undefined}>
      {name}
      {COLUMN_GLOSS[name] && <span className="gloss">{COLUMN_GLOSS[name]}</span>}
    </th>
  )
}

/** INFO 출력 모양 - 이름 값 두 칸 */
export function Fields({ title, fields }: { title?: string; fields: (Field | false | null | undefined)[] }) {
  return (
    <dl className="fields">
      {title && <h3># {title}</h3>}
      {fields.filter((field): field is Field => Boolean(field)).map(([name, value, tone]) => (
        <div key={name} className={tone}>
          <dt>
            {name}
            {FIELD_GLOSS[name.trim()] && <span className="gloss">{FIELD_GLOSS[name.trim()]}</span>}
          </dt>
          <dd>{value}</dd>
        </div>
      ))}
    </dl>
  )
}
