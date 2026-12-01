import { mkdirSync, writeFileSync } from 'node:fs'
import { dirname } from 'node:path'
import { vectorStyle } from '../../frontend/src/services/vector-style.ts'

const output = process.argv[2]
mkdirSync(dirname(output), { recursive: true })
writeFileSync(output, JSON.stringify(vectorStyle('night')))
