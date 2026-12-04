import React from 'react';
import classNames from 'classnames';
import styles from './style.module.less';

type Props = {
  className?: string;
};

const CopilotAvatar: React.FC<Props> = ({ className }) => {
  return (
    <span
      className={classNames(styles.leftAvatar, className)}
      aria-label="智能问数助手"
      title="智能问数助手"
    >
      <svg
        width="20"
        height="20"
        viewBox="0 0 24 24"
        fill="none"
        xmlns="http://www.w3.org/2000/svg"
      >
        <path
          d="M7.2 3.5C7.5 5.8 8.6 6.9 10.9 7.2C8.6 7.5 7.5 8.6 7.2 10.9C6.9 8.6 5.8 7.5 3.5 7.2C5.8 6.9 6.9 5.8 7.2 3.5Z"
          fill="currentColor"
        />
        <rect x="4.5" y="14.5" width="3.4" height="5.5" rx="1.7" fill="currentColor" opacity="0.82" />
        <rect x="10.3" y="10.5" width="3.4" height="9.5" rx="1.7" fill="currentColor" opacity="0.92" />
        <rect x="16.1" y="6.5" width="3.4" height="13.5" rx="1.7" fill="currentColor" />
      </svg>
    </span>
  );
};

export default CopilotAvatar;
