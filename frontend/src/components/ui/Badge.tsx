import clsx from 'clsx';
import type { MediaCategory } from '../../types';

const VARIANT_CLASSES: Record<string, string> = {
  gray:   'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-400',
  indigo: 'bg-indigo-100 dark:bg-indigo-900 text-indigo-700 dark:text-indigo-300',
  green:  'bg-green-100 dark:bg-green-900 text-green-700 dark:text-green-400',
  amber:  'bg-amber-100 dark:bg-amber-900 text-amber-700 dark:text-amber-400',
  red:    'bg-red-100 dark:bg-red-900 text-red-700 dark:text-red-400',
};

export function Badge({
  variant = 'gray',
  className,
  children,
}: {
  variant?: keyof typeof VARIANT_CLASSES;
  className?: string;
  children: React.ReactNode;
}) {
  return (
    <span className={clsx('inline-flex items-center px-2 py-0.5 rounded text-xs font-medium', VARIANT_CLASSES[variant], className)}>
      {children}
    </span>
  );
}

const CATEGORY_COLORS: Record<string, string> = {
  PRINT: 'bg-amber-100 dark:bg-amber-900 text-amber-800 dark:text-amber-300',
  AUDIO: 'bg-purple-100 dark:bg-purple-900 text-purple-800 dark:text-purple-300',
  VIDEO: 'bg-blue-100 dark:bg-blue-900 text-blue-800 dark:text-blue-300',
  GAME: 'bg-green-100 dark:bg-green-900 text-green-800 dark:text-green-300',
  OTHER: 'bg-gray-100 dark:bg-gray-700 text-gray-700 dark:text-gray-300',
};

export function CategoryBadge({ category }: { category: MediaCategory }) {
  return (
    <span className={clsx('inline-flex items-center px-2 py-0.5 rounded text-xs font-medium', CATEGORY_COLORS[category])}>
      {category}
    </span>
  );
}

export function ConditionBadge({ condition }: { condition: string }) {
  const colors: Record<string, string> = {
    MINT: 'bg-emerald-100 text-emerald-800',
    NEAR_MINT: 'bg-green-100 dark:bg-green-900 text-green-800 dark:text-green-300',
    VERY_GOOD: 'bg-teal-100 text-teal-800',
    GOOD: 'bg-yellow-100 dark:bg-yellow-900 text-yellow-800 dark:text-yellow-300',
    FAIR: 'bg-orange-100 dark:bg-orange-900 text-orange-800 dark:text-orange-300',
    POOR: 'bg-red-100 dark:bg-red-900 text-red-800 dark:text-red-300',
    UNKNOWN: 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-400',
  };
  return (
    <span className={clsx('inline-flex items-center px-2 py-0.5 rounded text-xs font-medium', colors[condition] ?? colors.UNKNOWN)}>
      {condition.replace('_', ' ')}
    </span>
  );
}
